package com.swupdater.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChecksumUtilTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun md5AndSha256MatchKnownVectors() {
        val file = tempFolder.newFile("abc.bin")
        file.writeText("abc")

        assertTrue(ChecksumUtil.verifyMd5(file, "900150983cd24fb0d6963f7d28e17f72"))
        assertTrue(ChecksumUtil.verifyMd5(file, "900150983CD24FB0D6963F7D28E17F72"))
        assertFalse(ChecksumUtil.verifyMd5(file, "00000000000000000000000000000000"))

        assertTrue(
            ChecksumUtil.verifySha256(
                file,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            )
        )
        assertFalse(ChecksumUtil.verifySha256(file, "deadbeef"))
    }

    @Test
    fun verifyFileSize() {
        val file: File = tempFolder.newFile("size.bin")
        file.writeBytes(ByteArray(1024))
        assertTrue(ChecksumUtil.verifyFileSize(file, 1024))
        assertFalse(ChecksumUtil.verifyFileSize(file, 2048))
    }
}
