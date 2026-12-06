package com.ismoilovdev.chipid

import com.ismoilovdev.chipid.core.Check
import com.ismoilovdev.chipid.core.PassiveAuth
import org.jmrtd.lds.SODFile
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import com.ismoilovdev.chipid.core.Bc
import com.ismoilovdev.chipid.core.MasterList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class PassiveAuthTest {
    private val dg1 = byteArrayOf(0x61, 0x03, 0x5F, 0x1F, 0x00)
    private val dg2 = ByteArray(300) { it.toByte() }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    private fun sod(h: TestPki.Hierarchy, hashes: Map<Int, ByteArray>): ByteArray =
        SODFile("SHA-256", "SHA256withECDSA", hashes, h.dscKeys.private, h.dsc, "BC").encoded

    private fun goodSod(h: TestPki.Hierarchy) = sod(h, mapOf(1 to sha256(dg1), 2 to sha256(dg2)))

    @Test
    fun fullChainVerifies() {
        val h = TestPki.hierarchy()
        val r = PassiveAuth.verify(goodSod(h), mapOf(1 to dg1, 2 to dg2), listOf(h.csca))

        assertEquals(Check.PASS, r.dataGroupHashes)
        assertEquals(Check.PASS, r.sodSignature)
        assertEquals(Check.PASS, r.cscaChain)
        assertEquals(Check.PASS, r.overall)
        assertEquals("SHA-256", r.digestAlgorithm)
        assertTrue(r.cscaSubject!!.contains("CSCA-TEST"))
        assertEquals(h.csca, r.csca)
    }

    @Test
    fun tamperedDataGroupFails() {
        val h = TestPki.hierarchy()
        val bad = dg2.copyOf().also { it[10] = 99 }
        val r = PassiveAuth.verify(goodSod(h), mapOf(1 to dg1, 2 to bad), listOf(h.csca))

        assertEquals(Check.FAIL, r.dataGroupHashes)
        assertEquals(Check.FAIL, r.perDataGroup[2])
        assertEquals(Check.PASS, r.perDataGroup[1])
        assertEquals(Check.FAIL, r.overall)
    }

    @Test
    fun unknownCscaIsNotAFailureButIsReported() {
        val h = TestPki.hierarchy()
        val other = TestPki.hierarchy("XX")
        val r = PassiveAuth.verify(goodSod(h), mapOf(1 to dg1, 2 to dg2), listOf(other.csca))

        assertEquals(Check.PASS, r.sodSignature)
        assertEquals(Check.UNKNOWN, r.cscaChain)
        assertEquals(Check.UNKNOWN, r.overall)
    }

    @Test
    fun cscaWithSameNameButWrongKeyFails() {
        val h = TestPki.hierarchy()
        val impostorKeys = TestPki.rsaKeys()
        val name = "C=UT, O=TEST, CN=CSCA-TEST" // same DN as the real CSCA, different key
        val impostor = TestPki.cert(name, name, impostorKeys.public, impostorKeys.private, ca = true)
        val r = PassiveAuth.verify(goodSod(h), mapOf(1 to dg1, 2 to dg2), listOf(impostor))

        assertEquals(Check.FAIL, r.cscaChain)
        assertEquals(Check.FAIL, r.overall)
    }

    @Test
    fun issuerNameInDifferentRdnOrderStillChains() {
        // Some states encode the DSC issuer with the RDNs in the opposite order to their CSCA
        // subject. X.500 treats those as different names; the key identifier and the signature
        // still prove the link.
        val cscaKeys = TestPki.rsaKeys()
        val csca = TestPki.cert("C=UT, O=TEST, CN=CSCA-TEST", "C=UT, O=TEST, CN=CSCA-TEST", cscaKeys.public, cscaKeys.private, ca = true)
        val dscKeys = TestPki.ecKeys()
        val dsc = TestPki.cert("C=UT, O=TEST, CN=DS-TEST", "CN=CSCA-TEST, O=TEST, C=UT", dscKeys.public, cscaKeys.private, ca = false, serial = 2)
        val h = TestPki.Hierarchy(cscaKeys, csca, dscKeys, dsc)
        val r = PassiveAuth.verify(goodSod(h), mapOf(1 to dg1, 2 to dg2), listOf(csca))

        assertEquals(Check.PASS, r.cscaChain)
        assertEquals(Check.PASS, r.overall)
    }

    @Test
    fun dataGroupNotReadIsSkipped() {
        val h = TestPki.hierarchy()
        val r = PassiveAuth.verify(goodSod(h), mapOf(1 to dg1), listOf(h.csca))

        assertEquals(Check.PASS, r.dataGroupHashes)
        assertEquals(Check.SKIPPED, r.perDataGroup[2])
    }

    @Test
    fun foreignCscaCannotVouchForAnotherCountry() {
        // A CSCA of country XX (in the trust list) issues a DSC whose issuer name claims to be
        // Utopia's CSCA. The key identifiers link it to the XX CSCA and its signature verifies,
        // but XX does not speak for Utopia.
        val xxKeys = TestPki.rsaKeys()
        val xxName = "C=XX, O=TEST, CN=CSCA-XX"
        val xx = TestPki.cert(xxName, xxName, xxKeys.public, xxKeys.private, ca = true, issuerPublicKey = xxKeys.public)
        val dscKeys = TestPki.ecKeys()
        val dsc = TestPki.cert("C=UT, O=TEST, CN=DS-TEST", "C=UT, O=TEST, CN=CSCA-TEST", dscKeys.public, xxKeys.private, ca = false, serial = 2, issuerPublicKey = xxKeys.public)
        val r = PassiveAuth.verify(goodSod(TestPki.Hierarchy(xxKeys, xx, dscKeys, dsc)), mapOf(1 to dg1, 2 to dg2), listOf(xx))

        assertEquals(Check.PASS, r.sodSignature)
        assertEquals(Check.FAIL, r.cscaChain)
        assertTrue(r.errors.toString(), r.errors.any { it.contains("issuer country UT") && it.contains("CSCA of XX") })
    }

    @Test
    fun sameCountryWithKeyIdentifiersStillChains() {
        val keys = TestPki.rsaKeys()
        val name = "C=UT, O=TEST, CN=CSCA-TEST"
        val csca = TestPki.cert(name, name, keys.public, keys.private, ca = true, issuerPublicKey = keys.public)
        val dscKeys = TestPki.ecKeys()
        val dsc = TestPki.cert("C=UT, O=TEST, CN=DS-TEST", "C=ut, O=TEST, CN=CSCA-TEST", dscKeys.public, keys.private, ca = false, serial = 2, issuerPublicKey = keys.public)
        val r = PassiveAuth.verify(goodSod(TestPki.Hierarchy(keys, csca, dscKeys, dsc)), mapOf(1 to dg1, 2 to dg2), listOf(csca))

        assertEquals(Check.PASS, r.cscaChain)
        assertEquals("UT", MasterList.country(r.csca!!.subjectX500Principal))
    }

    @Test
    fun anchorWhoseKeyUsageForbidsCertificateSigningIsIgnored() {
        val h = TestPki.hierarchy()
        val keys = h.cscaKeys
        val name = "C=UT, O=TEST, CN=CSCA-TEST"
        val noCertSign = TestPki.cert(name, name, keys.public, keys.private, ca = true, keyUsage = KeyUsage.digitalSignature)
        val r = PassiveAuth.verify(goodSod(h), mapOf(1 to dg1, 2 to dg2), listOf(noCertSign))

        assertEquals(Check.UNKNOWN, r.cscaChain)
    }

    @Test
    fun signedContentOfAnotherTypeIsNotAnSod() {
        // A valid DSC signature over the same bytes, but declared as plain "data".
        val h = TestPki.hierarchy()
        val content = CMSSignedData(PassiveAuth.unwrapSod(goodSod(h))).signedContent.content as ByteArray
        val gen = CMSSignedDataGenerator().apply {
            addSignerInfoGenerator(
                JcaSignerInfoGeneratorBuilder(JcaDigestCalculatorProviderBuilder().setProvider(Bc.provider).build())
                    .build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(Bc.provider).build(h.dscKeys.private), h.dsc),
            )
            addCertificates(JcaCertStore(listOf(h.dsc)))
        }
        val cms = gen.generate(CMSProcessableByteArray(content), true).encoded
        val r = PassiveAuth.verify(byteArrayOf(0x77, 0x82.toByte(), (cms.size shr 8).toByte(), cms.size.toByte()) + cms, mapOf(1 to dg1, 2 to dg2), listOf(h.csca))

        assertEquals(Check.FAIL, r.overall)
        assertTrue(r.errors.toString(), r.errors.any { it.contains("not an LDSSecurityObject") })
    }

    @Test
    fun malformedSodFailsCleanly() {
        val good = goodSod(TestPki.hierarchy())
        for (bad in listOf(byteArrayOf(), byteArrayOf(0x77), byteArrayOf(0x77, 0x80.toByte(), 0x30, 0x00), byteArrayOf(0x77, 0x84.toByte(), 1, 0, 0, 0), good.copyOf(good.size / 2))) {
            val r = PassiveAuth.verify(bad, mapOf(1 to dg1), emptyList())
            assertEquals(Check.FAIL, r.overall)
            assertTrue(r.errors.isNotEmpty())
        }
    }

    @Test
    fun listsDataGroupsFromTheSignedContent() {
        assertEquals(listOf(1, 2), PassiveAuth.listedDataGroups(goodSod(TestPki.hierarchy())))
    }
}
