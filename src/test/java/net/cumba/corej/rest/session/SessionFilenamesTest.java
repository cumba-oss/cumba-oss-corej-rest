package net.cumba.corej.rest.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** {@link SessionFilenames#violation}: the reason it gives completes "&lt;name&gt; …". */
class SessionFilenamesTest
{

    @Test
    void eachRefusalStatesItsReason()
    {
        assertThat(SessionFilenames.violation(null)).isEqualTo("must not be blank");
        assertThat(SessionFilenames.violation(" ")).isEqualTo("must not be blank");
        assertThat(SessionFilenames.violation("a/b"))
                .isEqualTo("must not contain a path separator");
        assertThat(SessionFilenames.violation("a\\b"))
                .isEqualTo("must not contain a path separator");
        assertThat(SessionFilenames.violation("a\0b"))
                .isEqualTo("must not contain a NUL character");
        assertThat(SessionFilenames.violation(".."))
                .isEqualTo("must not be a relative path segment");
    }


    @Test
    void aBareNameHasNoViolation()
    {
        assertThat(SessionFilenames.violation("DM.xpt")).isNull();
        assertThat(SessionFilenames.violation(".hidden")).isNull();
    }
}
