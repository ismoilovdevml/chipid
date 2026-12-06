package com.ismoilovdev.chipid.core

import java.time.LocalDate

/**
 * The headline answer on the result screen, decided from the individual checks. Kept here, away
 * from the UI, so the rules are unit-tested and the same on Android and iOS (ChipCore Verdict.swift).
 */
object Verdict {
    /** Why a document that did not fail is still not shown as plainly genuine. */
    enum class Reason { NONE, TEST_PKI, FOREIGN_SIGNER, USER_ANCHOR, ISSUER_UNVERIFIED, NO_CLONE_CHECK, EXPIRED }

    class Outcome(val check: Check, val reason: Reason)

    /** Data groups that hold the clone-protection keys: DG14 (Chip Authentication), DG15 (Active Authentication). */
    private val keyFiles = listOf(14, 15)

    /**
     * DG14/DG15 that EF.SOD lists but the chip did not hand over. A genuine chip always serves them
     * once access control succeeded; a clone that copied EF.SOD but cannot answer CA/AA hides them.
     */
    fun withheld(listedInSod: Collection<Int>, read: Collection<Int>): List<Int> =
        keyFiles.filter { it in listedInSod && it !in read }

    /**
     * PASS only when Chip or Active Authentication proved the chip holds a private key that cannot be
     * copied. A withheld key file counts as a failed check, not as "not offered".
     */
    fun chipGenuine(chipAuth: Check, activeAuth: Check?, withheld: List<Int>): Check = when {
        chipAuth == Check.PASS || activeAuth == Check.PASS -> Check.PASS
        withheld.isNotEmpty() || chipAuth == Check.FAIL || activeAuth == Check.FAIL -> Check.FAIL
        else -> Check.UNKNOWN
    }

    /** MRZ expiry YYMMDD (always 20YY, as on the result screen); valid through that day. */
    fun isExpired(yymmdd: String, today: LocalDate = LocalDate.now()): Boolean {
        if (yymmdd.length != 6 || !yymmdd.all(Char::isDigit)) return false
        val expiry = runCatching {
            LocalDate.of(2000 + yymmdd.substring(0, 2).toInt(), yymmdd.substring(2, 4).toInt(), yymmdd.substring(4, 6).toInt())
        }.getOrNull() ?: return false
        return today.isAfter(expiry)
    }

    /**
     * Green only if the data is signed by a trusted state CSCA from the verified list, the chip proved
     * it is not a clone, and the document is still valid. Anything else that did not fail is amber,
     * with the most important reason first.
     */
    fun decide(
        passive: Check,
        chipGenuine: Check,
        userAnchor: Boolean,
        testPki: Boolean,
        foreignSigner: Boolean,
        expired: Boolean,
    ): Outcome = when {
        passive == Check.FAIL || chipGenuine == Check.FAIL -> Outcome(Check.FAIL, Reason.NONE)
        testPki -> Outcome(Check.UNKNOWN, Reason.TEST_PKI)
        foreignSigner -> Outcome(Check.UNKNOWN, Reason.FOREIGN_SIGNER)
        userAnchor -> Outcome(Check.UNKNOWN, Reason.USER_ANCHOR)
        passive != Check.PASS -> Outcome(Check.UNKNOWN, Reason.ISSUER_UNVERIFIED)
        chipGenuine != Check.PASS -> Outcome(Check.UNKNOWN, Reason.NO_CLONE_CHECK)
        expired -> Outcome(Check.UNKNOWN, Reason.EXPIRED)
        else -> Outcome(Check.PASS, Reason.NONE)
    }
}
