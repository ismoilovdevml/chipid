package com.ismoilovdev.chipid.core

import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1String
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.AuthorityKeyIdentifier
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.SubjectKeyIdentifier
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.operator.DefaultAlgorithmNameFinder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * Passive Authentication (ICAO 9303 part 11, 5.1):
 *  1. every data group read from the chip hashes to the value stored in EF.SOD,
 *  2. EF.SOD's CMS signature verifies with the Document Signer certificate (DSC) inside it,
 *  3. the DSC is signed by a trusted Country Signing CA (CSCA) of the same country.
 * Proves the data was written by the issuing state and not altered. It does not prove the chip
 * itself is genuine; that is Chip/Active Authentication's job.
 *
 * EF.SOD is parsed once, by BouncyCastle: the hashes compared in step 1 are read from the very
 * content whose signature step 2 checks.
 */
object PassiveAuth {
    class Result(
        val digestAlgorithm: String,
        /** Every data group EF.SOD lists; SKIPPED for those not read. */
        val perDataGroup: Map<Int, Check>,
        val dataGroupHashes: Check,
        val sodSignature: Check,
        val signatureAlgorithm: String?,
        val cscaChain: Check,
        val dsc: X509Certificate?,
        /** The trust anchor the DSC chained to, so callers can tell where that trust came from. */
        val csca: X509Certificate?,
        val cscaSubject: String?,
        val dscValidNow: Boolean?,
        val ldsVersion: String?,
        val errors: List<String>,
    ) {
        val overall: Check get() = combine(dataGroupHashes, sodSignature, cscaChain)
    }

    /** id-icao-mrtd-security-ldsSecurityObject (ICAO 9303 part 10, 4.6.2). */
    const val LDS_SECURITY_OBJECT_OID = "2.23.136.1.1.1"

    /** EF.SOD content: LDSSecurityObject. */
    class SecurityObject(val digestOid: String, val hashes: Map<Int, ByteArray>, val ldsVersion: String?)

    private val converter by lazy { JcaX509CertificateConverter().setProvider(Bc.provider) }

    fun verify(sodBytes: ByteArray, dataGroups: Map<Int, ByteArray>, anchors: List<X509Certificate>): Result {
        val errors = mutableListOf<String>()
        val cms: CMSSignedData
        val sod: SecurityObject
        try {
            cms = CMSSignedData(unwrapSod(sodBytes))
            require(cms.signedContentTypeOID == LDS_SECURITY_OBJECT_OID) { "content type ${cms.signedContentTypeOID} is not an LDSSecurityObject" }
            sod = securityObject(cms.signedContent.content as ByteArray)
        } catch (e: Exception) {
            return Result("?", emptyMap(), Check.FAIL, Check.FAIL, null, Check.FAIL, null, null, null, null, null, listOf("EF.SOD: ${e.message}"))
        }

        val perDg = sod.hashes.keys.sorted().associateWith { dg ->
            val raw = dataGroups[dg] ?: return@associateWith Check.SKIPPED
            val actual = runCatching { MessageDigest.getInstance(sod.digestOid, Bc.provider).digest(raw) }.getOrNull()
            if (actual != null && actual.contentEquals(sod.hashes[dg])) Check.PASS
            else Check.FAIL.also { errors += if (actual == null) "DG$dg: unsupported digest ${sod.digestOid}" else "DG$dg hash mismatch" }
        }
        val extra = dataGroups.keys - sod.hashes.keys
        if (extra.isNotEmpty()) errors += "Read but not covered by SOD: ${extra.sorted().joinToString { "DG$it" }}"
        val hashes = when {
            perDg.values.any { it == Check.FAIL } || extra.isNotEmpty() -> Check.FAIL
            perDg.values.any { it == Check.PASS } -> Check.PASS
            else -> Check.UNKNOWN
        }

        var dsc: X509Certificate? = null
        var sigAlg: String? = null
        val sodSig = try {
            val signer = cms.signerInfos.signers.single()
            val holder = cms.certificates.getMatches(null).firstOrNull { signer.sid.match(it) }
                ?: error("DSC not embedded in SOD")
            dsc = converter.getCertificate(holder)
            sigAlg = signatureName(signer.digestAlgOID, signer.encryptionAlgOID)
            if (signer.verify(JcaSimpleSignerInfoVerifierBuilder().setProvider(Bc.provider).build(holder))) Check.PASS
            else Check.FAIL.also { errors += "SOD signature invalid" }
        } catch (e: Exception) {
            errors += "SOD signature: ${e.message}"
            Check.FAIL
        }

        var cscaSubject: String? = null
        var matched: X509Certificate? = null
        val chain = dsc?.let { cert ->
            // Narrow by name or key identifier; only the signature check below decides. Some issuers
            // encode the DSC issuer with RDNs in a different order than their CSCA subject.
            val issuer = cert.issuerX500Principal
            val candidates = anchors.filter {
                canSignCertificates(it) &&
                    (it.subjectX500Principal == issuer || sameRdns(it.subjectX500Principal, issuer) || keyIdMatches(cert, it))
            }.sortedByDescending { keyIdMatches(cert, it) }
            if (candidates.isEmpty()) {
                errors += "No CSCA for issuer ${cert.issuerX500Principal.name}"
                return@let Check.UNKNOWN
            }
            val ok = candidates.firstOrNull { csca ->
                try {
                    cert.verify(csca.publicKey, Bc.provider); true
                } catch (_: Exception) {
                    false
                }
            }
            if (ok == null) {
                errors += "DSC signature does not verify with any matching CSCA"
                return@let Check.FAIL
            }
            matched = ok
            cscaSubject = "${ok.subjectX500Principal.name} (serial ${ok.serialNumber.toString(16)})"
            // The CSCA vouches only for its own country: a DSC naming another country as its
            // issuer, signed by this CSCA's key, is not that other country's document.
            val claimed = MasterList.country(issuer)
            val actual = MasterList.country(ok.subjectX500Principal)
            if (claimed != null && actual != null && claimed != actual) {
                errors += "DSC names issuer country $claimed but is signed by the CSCA of $actual"
                Check.FAIL
            } else {
                Check.PASS
            }
        } ?: Check.FAIL

        val validNow = dsc?.let {
            val now = Date()
            !now.before(it.notBefore) && !now.after(it.notAfter)
        }
        return Result(
            digestName(sod.digestOid), perDg, hashes, sodSig, sigAlg, chain, dsc, matched, cscaSubject, validNow, sod.ldsVersion, errors,
        )
    }

    /** Data groups EF.SOD lists, for the reader to decide what to read. */
    fun listedDataGroups(sodBytes: ByteArray): List<Int> =
        securityObject(CMSSignedData(unwrapSod(sodBytes)).signedContent.content as ByteArray).hashes.keys.sorted()

    /**
     * LDSSecurityObject ::= SEQUENCE { version, hashAlgorithm AlgorithmIdentifier,
     *   dataGroupHashValues SEQUENCE OF SEQUENCE { dataGroupNumber INTEGER, hash OCTET STRING },
     *   ldsVersionInfo SEQUENCE { ldsVersion PrintableString, unicodeVersion PrintableString } OPTIONAL }
     */
    fun securityObject(content: ByteArray): SecurityObject {
        val seq = ASN1Sequence.getInstance(ASN1Primitive.fromByteArray(content))
        require(seq.size() >= 3) { "short LDSSecurityObject" }
        val alg = AlgorithmIdentifier.getInstance(seq.getObjectAt(1)).algorithm.id
        val hashes = linkedMapOf<Int, ByteArray>()
        ASN1Sequence.getInstance(seq.getObjectAt(2)).forEach { e ->
            val dgh = ASN1Sequence.getInstance(e)
            require(dgh.size() == 2) { "malformed DataGroupHash" }
            val dg = ASN1Integer.getInstance(dgh.getObjectAt(0)).intValueExact()
            require(dg in 1..16 && dg !in hashes) { "bad or repeated data group number $dg" }
            hashes[dg] = ASN1OctetString.getInstance(dgh.getObjectAt(1)).octets
        }
        val lds = if (seq.size() > 3) {
            runCatching {
                val raw = (ASN1Sequence.getInstance(seq.getObjectAt(3)).getObjectAt(0) as ASN1String).string
                // "0108" -> "1.8"
                if (raw.length == 4 && raw.all(Char::isDigit)) "${raw.take(2).toInt()}.${raw.takeLast(2).toInt()}" else raw
            }.getOrNull()
        } else null
        return SecurityObject(alg, hashes, lds)
    }

    /** EF.SOD is [APPLICATION 23] (tag 0x77) wrapping a CMS ContentInfo, with a definite length. */
    fun unwrapSod(bytes: ByteArray): ByteArray {
        require(bytes.size >= 2 && bytes[0] == 0x77.toByte()) { "not an EF.SOD (tag ${if (bytes.isEmpty()) "none" else "%02X".format(bytes[0])})" }
        var i = 1
        val first = bytes[i++].toInt() and 0xFF
        val len = when {
            first < 0x80 -> first
            first == 0x80 -> throw IllegalArgumentException("EF.SOD uses an indefinite length")
            else -> {
                val n = first and 0x7F
                require(n <= 3 && i + n <= bytes.size) { "EF.SOD length field is malformed" }
                var l = 0
                repeat(n) { l = (l shl 8) or (bytes[i++].toInt() and 0xFF) }
                l
            }
        }
        require(len <= bytes.size - i) { "EF.SOD is shorter than its length field ($len > ${bytes.size - i})" }
        return bytes.copyOfRange(i, i + len)
    }

    /**
     * A trust anchor whose key usage forbids certificate signing cannot vouch for a DSC. Basic
     * constraints are deliberately not required: real CSCAs in the BSI list (Turkey, Luxembourg)
     * carry CA:FALSE, while all 608 that have a key usage extension include keyCertSign.
     */
    fun canSignCertificates(c: X509Certificate): Boolean = c.keyUsage?.let { it.size > 5 && it[5] } ?: true

    /** Same set of RDNs regardless of order and case. */
    private fun sameRdns(a: X500Principal, b: X500Principal): Boolean {
        fun rdns(p: X500Principal) = X500Name.getInstance(p.encoded).rdNs.flatMap { rdn ->
            rdn.typesAndValues.map { "${it.type.id}=${it.value.toString().trim().lowercase()}" }
        }.toSet()
        return rdns(a) == rdns(b)
    }

    private fun keyIdMatches(dsc: X509Certificate, csca: X509Certificate): Boolean {
        val aki = dsc.getExtensionValue(Extension.authorityKeyIdentifier.id)?.let {
            AuthorityKeyIdentifier.getInstance(ASN1OctetString.getInstance(it).octets).keyIdentifierOctets
        } ?: return false
        val ski = csca.getExtensionValue(Extension.subjectKeyIdentifier.id)?.let {
            SubjectKeyIdentifier.getInstance(ASN1OctetString.getInstance(it).octets).keyIdentifier
        } ?: return false
        return aki.contentEquals(ski)
    }

    private val digestNames = mapOf(
        "1.3.14.3.2.26" to "SHA-1",
        "2.16.840.1.101.3.4.2.4" to "SHA-224",
        "2.16.840.1.101.3.4.2.1" to "SHA-256",
        "2.16.840.1.101.3.4.2.2" to "SHA-384",
        "2.16.840.1.101.3.4.2.3" to "SHA-512",
    )

    private fun digestName(oid: String) = digestNames[oid] ?: oid

    /** "SHA256withECDSA" style name from the SignerInfo's digest and signature algorithm OIDs. */
    private fun signatureName(digestOid: String, signatureOid: String): String {
        val finder = DefaultAlgorithmNameFinder()
        val sig = finder.getAlgorithmName(org.bouncycastle.asn1.ASN1ObjectIdentifier(signatureOid))
        if (sig.contains("WITH", ignoreCase = true)) return sig
        return "${digestName(digestOid).replace("-", "")}with$sig"
    }
}
