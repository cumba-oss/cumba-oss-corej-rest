package net.cumba.corej.rest.web;

import static org.assertj.core.api.Assertions.assertThat;

import net.cumba.corej.rest.report.ReportWriterUnavailableException;
import net.cumba.corej.rest.report.V2ReportFormatException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

/** The handlers whose answer hides a diagnosis from the client: it must reach the log instead. */
@ExtendWith(OutputCaptureExtension.class)
class RestExceptionHandlerTest
{

    @Test
    void anUnrecognisedReportShapeIsLoggedWithItsJsonPath(CapturedOutput aOutput)
    {
        // RS14: the comment said the message "reaches the log", but nothing logged it
        ProblemDetail p = new RestExceptionHandler().handleUnrecognisedReportShape(
                new V2ReportFormatException("Findings[3].rows: expected an array"));
        assertThat(p.getStatus()).isEqualTo(500);
        assertThat(p.getDetail()).isEqualTo("Stored findings document has an unrecognised shape")
                .doesNotContain("Findings[3]");
        assertThat(aOutput.getAll()).contains("WARN")
                .contains("Findings[3].rows: expected an array");
    }


    @Test
    void aMissingReportWriterIsAServerFaultWithAClearDetail()
    {
        // RS20 / RS-Q5: a deployment without the XLSX writer threw an IllegalStateException that
        // no handler mapped (a Boot default 500, not a ProblemDetail)
        ProblemDetail p = new RestExceptionHandler().handleReportWriterUnavailable(
                new ReportWriterUnavailableException("No XLSX report writer on the classpath"));
        assertThat(HttpStatus.valueOf(p.getStatus())).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(p.getDetail()).isEqualTo("No XLSX report writer on the classpath");
    }


    @Test
    void aDownloadOverItsLimitIs413WithTheLimitAsDetail()
    {
        net.cumba.corej.rest.session.DownloadTooLargeException tooLarge = new net.cumba.corej.rest.session.DownloadTooLargeException(
                20);
        ProblemDetail p = new RestExceptionHandler().handlePayloadTooLarge(tooLarge);
        assertThat(p.getStatus()).isEqualTo(413);
        assertThat(p.getDetail()).isEqualTo(tooLarge.getMessage());
    }


    @Test
    void aResponseStatusKeepsItsStatusAndGivesItsReasonOrElseItsMessage()
    {
        org.springframework.web.server.ResponseStatusException withReason = new org.springframework.web.server.ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "store is format 99");
        ProblemDetail p = new RestExceptionHandler().handleResponseStatus(withReason);
        assertThat(p.getStatus()).isEqualTo(503);
        assertThat(p.getDetail()).isEqualTo("store is format 99");

        org.springframework.web.server.ResponseStatusException without = new org.springframework.web.server.ResponseStatusException(
                HttpStatus.CONFLICT);
        ProblemDetail q = new RestExceptionHandler().handleResponseStatus(without);
        assertThat(q.getStatus()).isEqualTo(409);
        assertThat(q.getDetail()).isEqualTo(without.getMessage()).isNotBlank();
    }
}
