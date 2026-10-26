package net.cumba.corej.rest.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import javax.xml.parsers.ParserConfigurationException;
import net.cumba.cdisc.define.DefineXmlConverter;
import net.cumba.corej.rest.session.Session;
import net.cumba.corej.rest.session.SessionRegistry;
import net.cumba.corej.rest.session.UrlFileFetcher;
import net.cumba.corej.rest.web.dto.CreateSessionRequest;
import net.cumba.corej.rest.web.dto.CreateSessionResponse;
import net.cumba.corej.rest.web.dto.DefineVersionResponse;
import net.cumba.corej.rest.web.dto.FileUploadResponse;
import net.cumba.corej.rest.web.dto.RenameSessionRequest;
import net.cumba.corej.rest.web.dto.SessionSummary;
import net.cumba.corej.rest.web.dto.UrlUploadRequest;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.xml.sax.SAXException;

/**
 * Session lifecycle endpoints: create a session, stage files into it, and delete it. A session's
 * files can drive several check runs (created via the check endpoints); deletion is rejected while
 * any of those runs are in flight.
 */
@RestController
@RequestMapping("/api/sessions")
@Tag(name = "sessions", description = "Upload sessions and their staged files")
public class SessionController
{

    private final SessionRegistry registry;

    private final UrlFileFetcher urlFileFetcher;

    /**
     * Spring constructor; stores the injected collaborators.
     *
     * @param registry
     *            the session registry every endpoint works on
     * @param urlFileFetcher
     *            performs the server-side downloads of the from-URL endpoint
     */
    public SessionController(SessionRegistry registry, UrlFileFetcher urlFileFetcher)
    {
        this.registry = registry;
        this.urlFileFetcher = urlFileFetcher;
    }


    /**
     * {@code POST /api/sessions}: creates a session with a fresh id and an empty staging directory
     * and answers 201 with its location ({@code /api/sessions/<id>}).
     *
     * @param request
     *            optional body; {@code null}, or a {@code null} or blank name, creates an unnamed
     *            session
     * @return 201 with the session id and its (trimmed) name
     * @throws net.cumba.corej.rest.session.InvalidSessionNameException
     *             the trimmed name is too long or contains control characters (400)
     */
    @PostMapping
    @Operation(summary = "Create a new upload session",
            description = "Optionally names the session via a JSON body { name }; an empty body "
                    + "creates an unnamed session.")
    @ApiResponses(
    {
            @ApiResponse(responseCode = "201", description = "Session created"), @ApiResponse(
                    responseCode = "400", description = "Invalid session name", content = @Content)
    })
    public ResponseEntity<CreateSessionResponse> create(
            @RequestBody(required = false) @Nullable CreateSessionRequest request)
    {
        Session session = registry.create(request == null ? null : request.name());
        return ResponseEntity.created(URI.create("/api/sessions/" + session.id()))
                .body(new CreateSessionResponse(session.id(), session.name()));
    }


    /**
     * {@code GET /api/sessions}: a summary of every live session, newest first, ties broken by id.
     *
     * @return the summaries; empty when there are no sessions
     */
    @GetMapping
    @Operation(summary = "List upload sessions",
            description = "Returns a summary of every live session, most recently created first.")
    public List<SessionSummary> list()
    {
        return registry.all().stream().sorted(
                Comparator.comparing(Session::createdAt).reversed().thenComparing(Session::id))
                .map(SessionSummary::from).toList();
    }


    /**
     * {@code PATCH /api/sessions/{id}}: sets the session's display name, or clears it when the name
     * is {@code null} or blank, and refreshes its manifest. Not gated by in-flight runs.
     *
     * @param id
     *            the session id
     * @param request
     *            the new name
     * @return the updated session summary
     * @throws net.cumba.corej.rest.session.SessionNotFoundException
     *             unknown session (404)
     * @throws net.cumba.corej.rest.session.InvalidSessionNameException
     *             the trimmed name is too long or contains control characters (400)
     */
    @PatchMapping(path = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Rename a session",
            description = "Sets or clears (blank/null) the session's display name. Not gated by "
                    + "in-flight runs — it touches only metadata.")
    @ApiResponses(
    {
            @ApiResponse(responseCode = "200", description = "Updated session summary"),
            @ApiResponse(responseCode = "400", description = "Invalid session name",
                    content = @Content),
            @ApiResponse(responseCode = "404", description = "Unknown session", content = @Content)
    })
    public SessionSummary rename(@PathVariable String id, @RequestBody RenameSessionRequest request)
    {
        return SessionSummary.from(registry.rename(id, request.name()));
    }


    /**
     * {@code POST /api/sessions/{id}/files} (multipart): stages the uploaded {@code file} part
     * under the bare {@code filename} and refreshes the session's manifest; answers 201. The upload
     * stream is closed here.
     *
     * @param id
     *            the session id
     * @param filename
     *            the bare name to store the file under
     * @param file
     *            the uploaded content
     * @return 201 with the session id and the stored name and size; no define-reference expansion
     * @throws IOException
     *             when the upload cannot be read or stored (500)
     * @throws net.cumba.corej.rest.session.SessionNotFoundException
     *             unknown session (404)
     * @throws net.cumba.corej.rest.session.InvalidFilenameException
     *             a blank name or one carrying a path component (400)
     * @throws net.cumba.corej.rest.session.DuplicateFileException
     *             the name is already staged in the session (409)
     */
    @PostMapping(path = "/{id}/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Stage a file into a session",
            description = "Uploads one file under the given bare filename. The filename must not carry a path"
                    + " component, and a name may be uploaded at most once per session.")
    @ApiResponses(
    {
            @ApiResponse(responseCode = "201", description = "File staged"),
            @ApiResponse(responseCode = "400", description = "Filename missing or carries a path",
                    content = @Content),
            @ApiResponse(responseCode = "404", description = "Unknown session", content = @Content),
            @ApiResponse(responseCode = "409", description = "Filename already present",
                    content = @Content)
    })
    public ResponseEntity<FileUploadResponse> upload(@PathVariable String id,
            @RequestParam("filename") String filename, @RequestPart("file") MultipartFile file)
        throws IOException
    {
        Session.FileEntry entry;
        try (var in = file.getInputStream())
        {
            entry = registry.addFile(id, filename, in);
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(FileUploadResponse.plain(id, entry.filename(), entry.size()));
    }


    /**
     * {@code POST /api/sessions/{id}/files/from-url}: the server downloads the URL into the session
     * (see {@link UrlFileFetcher#fetch(String, String, String)}) and answers 201. When the staged
     * file is named {@code define.xml}, the datasets it references are downloaded too, best-effort;
     * the response lists which of them were staged and which were skipped, with the reason.
     *
     * @param id
     *            the session id
     * @param request
     *            the URL and an optional bare filename (derived from the URL path when blank)
     * @return 201 with the staged file's name and size and the define-reference outcome
     * @throws IOException
     *             on a transport or storage failure (500)
     * @throws net.cumba.corej.rest.session.InvalidUrlException
     *             a missing, malformed or non-http(s) URL, or a non-2xx remote answer (400)
     * @throws net.cumba.corej.rest.session.DownloadTooLargeException
     *             the download exceeds {@code corej.sessions.max-download-bytes} (413)
     * @throws net.cumba.corej.rest.session.InvalidFilenameException
     *             an invalid file name (400)
     * @throws net.cumba.corej.rest.session.SessionNotFoundException
     *             unknown session (404)
     * @throws net.cumba.corej.rest.session.DuplicateFileException
     *             the name is already staged in the session (409)
     */
    @PostMapping(path = "/{id}/files/from-url", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Stage a file into a session by URL",
            description = "The server downloads the http/https URL into the session under the given "
                    + "bare filename (derived from the URL path when omitted). Bounded by "
                    + "corej.sessions.max-download-bytes, by corej.sessions.download-timeout (the "
                    + "connect, the response headers, and the longest the body may go without a "
                    + "byte) and by corej.sessions.download-max-duration (the whole body); the "
                    + "JVM's global proxy system properties apply. A name may be staged at most once "
                    + "per session.")
    @ApiResponses(
    {
            @ApiResponse(responseCode = "201", description = "File staged"),
            @ApiResponse(responseCode = "400",
                    description = "Malformed/disallowed URL or invalid filename",
                    content = @Content),
            @ApiResponse(responseCode = "404", description = "Unknown session", content = @Content),
            @ApiResponse(responseCode = "409", description = "Filename already present",
                    content = @Content),
            @ApiResponse(responseCode = "413", description = "Download exceeds the size cap",
                    content = @Content)
    })
    public ResponseEntity<FileUploadResponse> uploadFromUrl(@PathVariable String id,
            @RequestBody UrlUploadRequest request)
        throws IOException
    {
        UrlFileFetcher.FetchResult fetched = urlFileFetcher.fetch(id, request.url(),
                request.filename());
        Session.FileEntry entry = fetched.entry();
        // F-rest-02: a Define-XML whose referenced datasets could not all be downloaded leaves the
        // session holding a PARTIAL study. The skip is still best-effort, but the caller is now
        // told exactly which references are missing instead of only a server-side LOG.warn.
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new FileUploadResponse(id, entry.filename(), entry.size(),
                        fetched.stagedReferences(), fetched.skippedReferences()));
    }


    /**
     * {@code DELETE /api/sessions/{id}}: removes the session, its staging directory and its
     * manifest; answers 204. A file or manifest that cannot be deleted is logged, not reported.
     *
     * @param id
     *            the session id
     * @return an empty 204 response
     * @throws net.cumba.corej.rest.session.SessionNotFoundException
     *             unknown session (404)
     * @throws net.cumba.corej.rest.session.SessionBusyException
     *             the session has a {@code PENDING} or {@code RUNNING} run (409)
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "Delete a session and its staged files",
            description = "Rejected (409) while any of the session's check runs are PENDING or RUNNING.")
    @ApiResponses(
    {
            @ApiResponse(responseCode = "204", description = "Session deleted"),
            @ApiResponse(responseCode = "404", description = "Unknown session", content = @Content),
            @ApiResponse(responseCode = "409", description = "Session has in-flight runs",
                    content = @Content)
    })
    public ResponseEntity<Void> delete(@PathVariable String id)
    {
        registry.delete(id);
        return ResponseEntity.noContent().build();
    }


    /**
     * {@code DELETE /api/sessions/{id}/files}: removes every staged file, keeps the now empty
     * session and refreshes its manifest; answers 204.
     *
     * @param id
     *            the session id
     * @return an empty 204 response
     * @throws IOException
     *             when a staged file cannot be deleted (500)
     * @throws net.cumba.corej.rest.session.SessionNotFoundException
     *             unknown session (404)
     * @throws net.cumba.corej.rest.session.SessionBusyException
     *             the session has a {@code PENDING} or {@code RUNNING} run (409)
     */
    @DeleteMapping("/{id}/files")
    @Operation(summary = "Delete all staged files from a session",
            description = "Removes every staged file but keeps the (empty) session. Rejected (409) "
                    + "while any of the session's check runs are PENDING or RUNNING.")
    @ApiResponses(
    {
            @ApiResponse(responseCode = "204", description = "All files deleted"),
            @ApiResponse(responseCode = "404", description = "Unknown session", content = @Content),
            @ApiResponse(responseCode = "409", description = "Session has in-flight runs",
                    content = @Content)
    })
    public ResponseEntity<Void> deleteAllFiles(@PathVariable String id) throws IOException
    {
        registry.deleteAllFiles(id);
        return ResponseEntity.noContent().build();
    }


    /**
     * {@code DELETE /api/sessions/{id}/files/{filename}}: removes one staged file and refreshes the
     * session's manifest; answers 204.
     *
     * @param id
     *            the session id
     * @param filename
     *            the bare name of the staged file
     * @return an empty 204 response
     * @throws IOException
     *             when the file cannot be deleted (500)
     * @throws net.cumba.corej.rest.session.SessionNotFoundException
     *             unknown session (404)
     * @throws net.cumba.corej.rest.session.SessionBusyException
     *             the session has a {@code PENDING} or {@code RUNNING} run (409)
     * @throws net.cumba.corej.rest.session.InvalidFilenameException
     *             a blank name or one carrying a path component (400)
     * @throws net.cumba.corej.rest.session.SessionFileNotFoundException
     *             no such file in the session (404)
     */
    @DeleteMapping("/{id}/files/{filename}")
    @Operation(summary = "Delete one staged file from a session",
            description = "Removes the file with the given bare name. Rejected (409) while any of "
                    + "the session's check runs are PENDING or RUNNING.")
    @ApiResponses(
    {
            @ApiResponse(responseCode = "204", description = "File deleted"),
            @ApiResponse(responseCode = "400", description = "Filename carries a path",
                    content = @Content),
            @ApiResponse(responseCode = "404", description = "Unknown session or file",
                    content = @Content),
            @ApiResponse(responseCode = "409", description = "Session has in-flight runs",
                    content = @Content)
    })
    public ResponseEntity<Void> deleteFile(@PathVariable String id, @PathVariable String filename)
        throws IOException
    {
        registry.deleteFile(id, filename);
        return ResponseEntity.noContent().build();
    }


    /**
     * {@code GET /api/sessions/{id}/files/{filename}/define-version}: parses the staged file and
     * reports its Define-XML version. A file that is not XML or cannot be parsed is not an error:
     * both response fields are then {@code null}.
     *
     * @param id
     *            the session id
     * @param filename
     *            the bare name of a staged file
     * @return the detected version label and {@code def:DefineVersion}, or two {@code null}s
     * @throws net.cumba.corej.rest.session.SessionNotFoundException
     *             unknown session (404)
     * @throws net.cumba.corej.rest.session.InvalidFilenameException
     *             a blank name or one carrying a path component (400)
     * @throws net.cumba.corej.rest.session.SessionFileNotFoundException
     *             no such file in the session (404)
     */
    @GetMapping("/{id}/files/{filename}/define-version")
    @Operation(summary = "Detect the Define-XML version of a staged file",
            description = "Parses the named file and reports the detected Define-XML version "
                    + "(1.0 / 2.0 / 2.1) from its content. Both response fields are null when the "
                    + "file is not a recognisable Define-XML document. The web UI calls this when a "
                    + "define.xml is selected to pre-fill the define-version field.")
    @ApiResponses(
    {
            @ApiResponse(responseCode = "200",
                    description = "Detected version (fields null if undeterminable)"),
            @ApiResponse(responseCode = "400", description = "Filename carries a path",
                    content = @Content),
            @ApiResponse(responseCode = "404", description = "Unknown session or file",
                    content = @Content)
    })
    public DefineVersionResponse defineVersion(@PathVariable String id,
            @PathVariable String filename)
    {
        Path path = registry.filePath(id, filename);
        DefineXmlConverter.Version version = detectVersion(path);
        return new DefineVersionResponse(version == null ? null : version.label(),
                version == null ? null : version.defineVersion());
    }


    /** Detect the version of a file, treating a non-XML / unparsable file as undeterminable. */
    private static DefineXmlConverter.@Nullable Version detectVersion(Path path)
    {
        try
        {
            return DefineXmlConverter.forFile(path).detectInputVersion();
        }
        catch (IOException | SAXException | ParserConfigurationException _)
        {
            return null;
        }
    }
}
