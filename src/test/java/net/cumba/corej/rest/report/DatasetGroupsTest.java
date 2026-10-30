package net.cumba.corej.rest.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link DatasetGroups}: its file list is never null and is a copy of the one it is given. */
class DatasetGroupsTest
{

    @Test
    void aNullFileListIsEmptyAndAGivenOneIsCopied()
    {
        assertThat(new DatasetGroups(null, 0, false).files()).isEmpty();

        FileGroup dm = new FileGroup("dm.xpt", null, null, null, List.of());
        List<FileGroup> given = new ArrayList<>(List.of(dm));
        DatasetGroups groups = new DatasetGroups(given, 1, false);
        given.clear();

        assertThat(groups.files()).containsExactly(dm);
    }
}
