package com.ismoilovdev.chipid

import com.ismoilovdev.chipid.core.Check
import com.ismoilovdev.chipid.core.PassiveAuth
import com.ismoilovdev.chipid.core.Verdict
import com.ismoilovdev.chipid.core.Verdict.Reason
import org.jmrtd.lds.SODFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.time.LocalDate

class VerdictTest {
    private fun decide(
        passive: Check = Check.PASS, chip: Check = Check.PASS, user: Boolean = false, test: Boolean = false,
        foreign: Boolean = false, expired: Boolean = false,
    ) = Verdict.decide(passive, chip, user, test, foreign, expired).let { it.check to it.reason }

    @Test
    fun greenOnlyWhenEverythingIsProven() {
        assertEquals(Check.PASS to Reason.NONE, decide())
    }

    @Test
    fun genuineDataOnAChipThatProvedNothingIsNotGreen() {
        // Passive Authentication alone cannot tell a clone from the original.
        assertEquals(Check.UNKNOWN to Reason.NO_CLONE_CHECK, decide(chip = Check.UNKNOWN))
    }

    @Test
    fun failuresWin() {
        assertEquals(Check.FAIL, decide(passive = Check.FAIL).first)
        assertEquals(Check.FAIL, decide(chip = Check.FAIL, test = true).first)
    }

    @Test
    fun warningsAreRankedByImportance() {
        assertEquals(Reason.TEST_PKI, decide(test = true, foreign = true, chip = Check.UNKNOWN).second)
        assertEquals(Reason.FOREIGN_SIGNER, decide(foreign = true, user = true).second)
        assertEquals(Reason.USER_ANCHOR, decide(user = true, expired = true).second)
        assertEquals(Reason.ISSUER_UNVERIFIED, decide(passive = Check.UNKNOWN, chip = Check.UNKNOWN).second)
        assertEquals(Reason.NO_CLONE_CHECK, decide(chip = Check.UNKNOWN, expired = true).second)
        assertEquals(Check.UNKNOWN to Reason.EXPIRED, decide(expired = true))
    }

    @Test
    fun withheldKeyFileMakesTheCloneCheckFail() {
        assertEquals(listOf(15), Verdict.withheld(listOf(1, 2, 15), listOf(1, 2)))
        assertEquals(listOf(14, 15), Verdict.withheld(listOf(1, 2, 14, 15), listOf(1, 2)))
        assertEquals(emptyList<Int>(), Verdict.withheld(listOf(1, 2), listOf(1, 2)))
        assertEquals(Check.FAIL, Verdict.chipGenuine(Check.SKIPPED, null, listOf(15)))
        assertEquals(Check.UNKNOWN, Verdict.chipGenuine(Check.SKIPPED, null, emptyList()))
        // A chip that proved itself with CA is genuine even if DG15 failed to transfer.
        assertEquals(Check.PASS, Verdict.chipGenuine(Check.PASS, null, listOf(15)))
    }

    @Test
    fun cloneThatHidesDg15IsCaught() {
        // EF.SOD, DG1 and DG2 copied from a real document onto a blank card that answers
        // "file not found" for DG15: every signature still verifies.
        val dg1 = byteArrayOf(0x61, 0x03, 0x5F, 0x1F, 0x00)
        val dg2 = ByteArray(300) { it.toByte() }
        val dg15 = ByteArray(40) { 7 }
        fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        val h = TestPki.hierarchy()
        val sod = SODFile("SHA-256", "SHA256withECDSA", mapOf(1 to sha256(dg1), 2 to sha256(dg2), 15 to sha256(dg15)), h.dscKeys.private, h.dsc, "BC").encoded
        val read = mapOf(1 to dg1, 2 to dg2)
        val pa = PassiveAuth.verify(sod, read, listOf(h.csca))
        assertEquals(Check.PASS, pa.overall)

        val withheld = Verdict.withheld(pa.perDataGroup.keys, read.keys)
        assertEquals(listOf(15), withheld)
        val chip = Verdict.chipGenuine(Check.SKIPPED, null, withheld)
        assertEquals(Check.FAIL, Verdict.decide(pa.overall, chip, false, false, false, false).check)
    }

    @Test
    fun expiryIsInclusiveOfTheLastDay() {
        val today = LocalDate.of(2026, 12, 6)
        assertFalse(Verdict.isExpired("261206", today))
        assertTrue(Verdict.isExpired("261205", today))
        assertFalse(Verdict.isExpired("361231", today))
        assertFalse(Verdict.isExpired("26<<06", today))
        assertFalse(Verdict.isExpired("261332", today))
    }
}
