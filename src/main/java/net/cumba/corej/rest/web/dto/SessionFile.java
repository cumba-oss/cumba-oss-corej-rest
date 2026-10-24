package net.cumba.corej.rest.web.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import net.cumba.corej.rest.session.Session;

/** One file staged into a session. */
@Schema(description = "A file staged into a session")
public record SessionFile(@Schema(description = "Stored (bare) file name") String filename,
        @Schema(description = "Stored size in bytes") long sizeBytes,
        @Schema(description = "Upload time (ISO-8601, UTC)") String uploadedAt)
{

    /**
     * Projects a session's file entry onto the wire shape.
     *
     * @param entry
     *            the stored file entry
     * @return the DTO
     */
    public static SessionFile from(Session.FileEntry entry)
    {
        return new SessionFile(entry.filename(), entry.size(), entry.uploadedAt().toString());
    }
}
