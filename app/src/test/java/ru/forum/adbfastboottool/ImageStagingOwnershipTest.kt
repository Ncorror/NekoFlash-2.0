package ru.forum.adbfastboottool

import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Host filesystem can create hard links even when the unprivileged Android app cannot. */
class ImageStagingOwnershipTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun actualHardLinkCountsProtectExistingResults() {
        val prior = temporary.newFile("published.img").apply { writeText("keep the published file") }.toPath()
        val staging = temporary.root.toPath().resolve("staging.img")
        fun links(path: java.nio.file.Path): Long =
            (Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
        assertTrue(mayReclaimImageStagingBlocks(links(prior)))
        Files.createLink(staging, prior)
        assertEquals(2L, links(staging))
        assertFalse(mayReclaimImageStagingBlocks(links(staging)))
        Files.delete(staging)
        assertEquals("keep the published file", prior.toFile().readText())
        assertEquals(1L, links(prior))
        assertFalse(mayReclaimImageStagingBlocks(0L))
        assertFalse(mayReclaimImageStagingBlocks(Long.MAX_VALUE))
    }
}
