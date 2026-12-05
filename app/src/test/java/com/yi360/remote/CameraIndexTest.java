package com.yi360.remote;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class CameraIndexTest {
    private static final String ROOT = GalleryActivity.CameraIndex.ROOT;

    private static class Index extends GalleryActivity.CameraIndex {
        final Map<String, String> pages = new HashMap<>();

        @Override List<String> links(String folder) throws IOException {
            String html = pages.get(folder);
            if (html == null) throw new IOException("HTTP 404");
            return parseLinks(folder, html);
        }
    }

    private static String links(String... names) {
        StringBuilder html = new StringBuilder();
        for (String name : names) html.append("<a href=\"").append(name).append("\"></a>");
        return html.toString();
    }

    @Test public void keepsReadableFoldersAndFlagsOnlyPartialScans() throws Exception {
        Index index = new Index();
        index.pages.put(ROOT, links("100MEDIA", "100MEDIA/", "101MEDIA/", "102MEDIA/"));
        index.pages.put(ROOT + "100MEDIA/", links("../", "A.JPG"));
        index.pages.put(ROOT + "102MEDIA/", links("B.MP4"));
        List<Integer> snapshots = new ArrayList<>();
        index.scan(() -> snapshots.add(index.media.size()));
        assertEquals(Collections.singletonList(1), snapshots);
        assertEquals(2, index.media.size());
        assertTrue(index.media.contains(ROOT + "100MEDIA/A.JPG"));
        assertTrue(index.media.contains(ROOT + "102MEDIA/B.MP4"));
        assertEquals(3, index.readFolders);
        assertEquals(1, index.unreadableFolders);
        assertTrue(index.warning().contains("Partial"));
    }

    @Test public void reportsRootErrorInsteadOfAnEmptyCard() {
        Index index = new Index();
        IOException error = assertThrows(IOException.class, () -> index.scan(() -> {}));
        assertEquals("HTTP 404", error.getMessage());
    }

    @Test public void reportsTheFolderLimitOnlyWhenItDropsADirectory() throws Exception {
        for (int extra = 0; extra <= 1; extra++) {
            Index index = new Index();
            List<String> dirs = new ArrayList<>();
            for (int i = 1; i < Index.MAX_FOLDERS + extra; i++) {
                String folder = "folder" + i + "/";
                dirs.add(folder);
                dirs.add(folder);
                index.pages.put(ROOT + folder, links("A.JPG"));
            }
            index.pages.put(ROOT, links(dirs.toArray(new String[0])));
            index.scan(() -> {});
            assertEquals(Index.MAX_FOLDERS - 1, index.media.size());
            assertEquals(extra == 1, index.folderLimit);
            assertEquals(extra == 0, index.warning().isEmpty());
        }
    }

    @Test public void matchesOnlyListedUniqueSiblingsWithoutPublishingSidecars() throws Exception {
        Index index = new Index();
        index.pages.put(ROOT, links("100MEDIA/", "101MEDIA/"));
        String folder = ROOT + "100MEDIA/";
        index.pages.put(folder, links("A_360.mp4", "A_360_thm.THM", "A.JPG", "a_thm.THM",
            "B.JPG", "B.MP4", "B_thm.THM", "C.JPG", "D.JPG", "D_360_thm.THM"));
        index.pages.put(ROOT + "101MEDIA/", links("C_thm.THM"));
        index.scan(() -> {});
        Map<String, String> matches = index.matchThumbnails();
        assertEquals(folder + "A_360_thm.THM", matches.get(folder + "A_360.mp4"));
        assertEquals(folder + "a_thm.THM", matches.get(folder + "A.JPG"));
        assertNull(matches.get(folder + "B.JPG"));
        assertNull(matches.get(folder + "B.MP4"));
        assertNull(matches.get(folder + "C.JPG"));
        assertNull(matches.get(folder + "D.JPG"));
        assertEquals(6, index.media.size());
        assertEquals(2, matches.size());
    }

    @Test public void ignoresOffCameraLinksAndOtherFiles() {
        assertEquals(Arrays.asList(ROOT + "100MEDIA/", ROOT + "A.JPG", ROOT + "A_thm.THM"),
            Index.parseLinks(ROOT, links("100MEDIA", "A.JPG", "A_thm.THM", "http://example.org/A.JPG",
                "http://192.168.42.1:8000/DCIM/A_thm.THM", "../A.JPG", "README.TXT", "?sort=name")));
        assertEquals(Collections.emptyList(), Index.parseLinks(ROOT, ""));
    }
}
