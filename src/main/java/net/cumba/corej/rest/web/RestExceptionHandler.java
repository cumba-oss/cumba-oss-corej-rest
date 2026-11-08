package net.cumba.corej.rest.web;

import java.io.UncheckedIOException;
import net.cumba.corej.rest.report.ReportWriterUnavailableException;
import net.cumba.corej.rest.report.V2ReportFormatException;
import net.cumba.corej.rest.run.BadRunRequestException;
import net.cumba.corej.rest.run.CheckRunRequestKeys;
import net.cumba.corej.rest.run.CollectedDateDeclarationDeserializer;
import net.cumba.corej.rest.run.RuleDefinitionNotFoundException;
import net.cumba.corej.rest.run.RunConflictException;
import net.cumba.corej.rest.run.RunNotFoundException;
import net.cumba.corej.rest.session.DownloadTooLargeException;
import net.cumba.corej.rest.session.DuplicateFileException;
import net.cumba.corej.rest.session.InvalidFilenameException;
import net.cumba.corej.rest.session.InvalidSessionNameException;
import net.cumba.corej.rest.session.InvalidUrlException;
import net.cumba.corej.rest.session.SessionBusyException;
import net.cumba.corej.rest.session.SessionFileNotFoundException;
import net.cumba.corej.rest.session.SessionNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/**
 * Maps the service's domain exceptions to RFC-7807 problem responses across the session and check
 * endpoints.
 */
@RestControllerAdvice
public class RestExceptionHandler
{

    private static final Logger LOG = LoggerFactory.getLogger(RestExceptionHandler.class);

    /**
     * Answers an unknown session, session file, check run or rule definition with HTTP 404.
     *
     * @param ex
     *            the {@link SessionNotFoundException}, {@link SessionFileNotFoundException},
     *            {@link RunNotFoundException} or {@link RuleDefinitionNotFoundException}
     * @return a 404 problem whose detail is the exception message
     */
    @ExceptionHandler(
    {
            SessionNotFoundException.class, SessionFileNotFoundException.class,
            RunNotFoundException.class, RuleDefinitionNotFoundException.class
    })
    public ProblemDetail handleNotFound(RuntimeException ex)
    {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }


    /**
     * HTTP 400 for an invalid upload filename, session name, check-run request or ingest URL.
     *
     * @param ex
     *            the {@link InvalidFilenameException}, {@link InvalidSessionNameException},
     *            {@link BadRunRequestException} or {@link InvalidUrlException}
     * @return a 400 problem whose detail is the exception message
     */
    @ExceptionHandler(
    {
            InvalidFilenameException.class, InvalidSessionNameException.class,
            BadRunRequestException.class, InvalidUrlException.class
    })
    public ProblemDetail handleBadRequest(RuntimeException ex)
    {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
    }


    /**
     * Answers a URL-ingest download over the configured size limit with HTTP 413.
     *
     * @param ex
     *            the exception naming the limit
     * @return a 413 problem whose detail is the exception message
     */
    @ExceptionHandler(DownloadTooLargeException.class)
    public ProblemDetail handlePayloadTooLarge(DownloadTooLargeException ex)
    {
        // 413; HttpStatus.PAYLOAD_TOO_LARGE is deprecated in favour of CONTENT_TOO_LARGE.
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, ex.getMessage());
    }


    /**
     * Answers a request body that cannot be read or parsed with HTTP 400. The parser's message is
     * not echoed; the detail is a fixed text — except a refused {@code collectedDates} value, whose
     * detail names the field and our own reason (T2 O-L4 / O-L5), and a top-level key the check run
     * request does not know, whose detail names the key and the keys it knows (T2fix2).
     *
     * @param ex
     *            the unreadable-body exception (unused beyond selecting this handler)
     * @return a 400 problem with a fixed detail
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ProblemDetail handleUnreadableBody(HttpMessageNotReadableException ex)
    {
        // T2 O-L4 / O-L5 (PLAN-corej-engine-pack-l-gaps): a refused collectedDates value is named,
        // as a declaration the engine refuses is ('collectedDates': ...) — the reason is our own
        // text (an unknown key quoted printable and bounded), never the parser's message
        for (Throwable t = ex.getCause(); t != null; t = t.getCause())
        {
            if (t instanceof CollectedDateDeclarationDeserializer.RefusedException refused)
            {
                return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                        "'collectedDates': " + refused.reason());
            }
            // T2fix2: a top-level key the check run request does not know is named the same way
            if (t instanceof CheckRunRequestKeys.UnknownKeyException unknown)
            {
                return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, unknown.detail());
            }
        }
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "Malformed or unreadable request body");
    }


    /**
     * Answers a server-side storage fault with HTTP 500.
     *
     * @param ex
     *            the storage failure
     * @return a 500 problem whose detail is the exception message, or a fixed text when the message
     *         is {@code null} or blank
     */
    @ExceptionHandler(UncheckedIOException.class)
    public ProblemDetail handleStorageFailure(UncheckedIOException ex)
    {
        // A server-side storage fault: a report, v2 report, XLSX, execution log, rule-definition
        // or session-directory operation that could not be completed.
        //
        // F-rest-05: report the ACTUAL cause. Every producer in ReportStore throws with a message
        // naming both the artifact and the run id ("Corrupt report file for run <id>"), and this
        // handler used to replace all of them with the constant "Failed to read stored findings" —
        // so a corrupt *report* was reported as a *findings* failure and the run id, the one piece
        // of information that makes the 500 actionable, was dropped. These messages are written by
        // this service, carry no user input beyond the run id, and are the diagnosis.
        String detail = ex.getMessage();
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                detail == null || detail.isBlank() ? "Failed to read stored report data" : detail);
    }


    /**
     * HTTP 500 for a stored v2 report whose shape the findings projection does not recognise.
     *
     * @param ex
     *            the shape mismatch; its message (with the offending JSON path) is logged at WARN,
     *            not put in the response
     * @return a 500 problem with a fixed detail
     */
    @ExceptionHandler(V2ReportFormatException.class)
    public ProblemDetail handleUnrecognisedReportShape(V2ReportFormatException ex)
    {
        // The stored v2 report does not have the shape the findings projection reads. Answering
        // 500 rather than an empty page is the point: a lenient fallback would serve silently
        // empty columns. The exception message (with the offending JSON path) is the diagnosis,
        // so it goes to the log (RS14: it used to go nowhere).
        LOG.warn("Stored v2 report has an unrecognised shape: {}", ex.getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "Stored findings document has an unrecognised shape");
    }


    /**
     * HTTP 500 for a report format whose writer this deployment does not install (RS20): a
     * deployment fault, with the message naming the missing writer as the detail.
     *
     * @param ex
     *            the missing writer
     * @return a 500 problem whose detail is the exception message
     */
    @ExceptionHandler(ReportWriterUnavailableException.class)
    public ProblemDetail handleReportWriterUnavailable(ReportWriterUnavailableException ex)
    {
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, ex.getMessage());
    }


    /**
     * Answers a duplicate upload, the deletion of a session with in-flight runs, or a run-state
     * conflict with HTTP 409.
     *
     * @param ex
     *            the {@link DuplicateFileException}, {@link SessionBusyException} or
     *            {@link RunConflictException}
     * @return a 409 problem whose detail is the exception message
     */
    @ExceptionHandler(
    {
            DuplicateFileException.class, SessionBusyException.class, RunConflictException.class
    })
    public ProblemDetail handleConflict(RuntimeException ex)
    {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }


    /**
     * A {@link ResponseStatusException} carries its own status (the /meta endpoint answers 503 for
     * an old-format metadata store, REST L4); rendered in the same ProblemDetail shape as every
     * other error here, with the reason as the detail.
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ProblemDetail handleResponseStatus(ResponseStatusException ex)
    {
        return ProblemDetail.forStatusAndDetail(ex.getStatusCode(),
                ex.getReason() != null ? ex.getReason() : ex.getMessage());
    }
}
