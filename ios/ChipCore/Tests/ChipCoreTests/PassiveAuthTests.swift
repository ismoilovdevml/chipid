import XCTest
@testable import ChipCore

final class PassiveAuthTests: XCTestCase {
    let dg1 = BcFixtures.bytes("dg1")
    let dg2 = BcFixtures.bytes("dg2")
    let sod = BcFixtures.bytes("sod")

    func testFullChainVerifies() {
        let csca = BcFixtures.cert("csca")
        let r = PassiveAuth.verify(sod: sod, dataGroups: [1: dg1, 2: dg2], anchors: [csca])
        XCTAssertEqual(r.dataGroupHashes, .pass)
        XCTAssertEqual(r.sodSignature, .pass)
        XCTAssertEqual(r.cscaChain, .pass)
        XCTAssertEqual(r.overall, .pass)
        XCTAssertEqual(r.digestAlgorithm, "SHA-256")
        XCTAssertTrue(r.cscaSubject!.contains("CSCA-TEST"))
        XCTAssertEqual(r.csca?.der, csca.der)
        XCTAssertEqual(r.dsc?.subjectCountry, "UT")
        XCTAssertEqual(r.dscValidNow, true)
        XCTAssertTrue(r.errors.isEmpty, "\(r.errors)")
    }

    func testTamperedDataGroupFails() {
        var bad = dg2
        bad[10] = 99
        let r = PassiveAuth.verify(sod: sod, dataGroups: [1: dg1, 2: bad], anchors: [BcFixtures.cert("csca")])
        XCTAssertEqual(r.dataGroupHashes, .fail)
        XCTAssertEqual(r.perDataGroup[2], .fail)
        XCTAssertEqual(r.perDataGroup[1], .pass)
        XCTAssertEqual(r.overall, .fail)
    }

    func testTamperedSodSignatureFails() {
        var bad = sod
        // Flip a byte inside the signed LDSSecurityObject (a DG hash), keeping the DER valid.
        let target = BcFixtures.all["sod"]!.range(of: Digest.sha256(dg2).map { String(format: "%02x", $0) }.joined())!
        let index = BcFixtures.all["sod"]!.distance(from: BcFixtures.all["sod"]!.startIndex, to: target.lowerBound) / 2
        bad[index] ^= 0x01
        let r = PassiveAuth.verify(sod: bad, dataGroups: [1: dg1], anchors: [BcFixtures.cert("csca")])
        XCTAssertEqual(r.sodSignature, .fail)
        XCTAssertEqual(r.overall, .fail)
    }

    func testUnknownCscaIsNotAFailureButIsReported() {
        let r = PassiveAuth.verify(sod: sod, dataGroups: [1: dg1, 2: dg2], anchors: [BcFixtures.cert("otherCsca")])
        XCTAssertEqual(r.sodSignature, .pass)
        XCTAssertEqual(r.cscaChain, .unknown)
        XCTAssertEqual(r.overall, .unknown)
    }

    func testCscaWithSameNameButWrongKeyFails() {
        let r = PassiveAuth.verify(sod: sod, dataGroups: [1: dg1, 2: dg2], anchors: [BcFixtures.cert("impostorCsca")])
        XCTAssertEqual(r.cscaChain, .fail)
        XCTAssertEqual(r.overall, .fail)
    }

    func testIssuerNameInDifferentRdnOrderStillChains() {
        let r = PassiveAuth.verify(sod: BcFixtures.bytes("reversedSod"), dataGroups: [1: dg1, 2: dg2], anchors: [BcFixtures.cert("reversedCsca")])
        XCTAssertEqual(r.cscaChain, .pass)
        XCTAssertEqual(r.overall, .pass)
    }

    func testDataGroupNotReadIsSkipped() {
        let r = PassiveAuth.verify(sod: sod, dataGroups: [1: dg1], anchors: [BcFixtures.cert("csca")])
        XCTAssertEqual(r.dataGroupHashes, .pass)
        XCTAssertEqual(r.perDataGroup[2], .skipped)
    }

    func testGarbageSodFailsCleanly() {
        let r = PassiveAuth.verify(sod: [0x77, 0x02, 0x30, 0x00], dataGroups: [1: dg1], anchors: [])
        XCTAssertEqual(r.overall, .fail)
        XCTAssertFalse(r.errors.isEmpty)
    }
}

final class ActiveAuthTests: XCTestCase {
    let challenge = BcFixtures.bytes("challenge")

    func testRsaIso9796WithImplicitSha1Verifies() {
        let r = ActiveAuth.verify(dg15: BcFixtures.bytes("rsaSha1Dg15"), challenge: challenge, response: BcFixtures.bytes("rsaSha1Sig"), signatureAlgorithmOid: nil)
        XCTAssertEqual(r.check, .pass, r.detail ?? "")
        XCTAssertEqual(r.digest, "SHA-1")
    }

    func testRsaIso9796WithExplicitSha256Verifies() {
        let r = ActiveAuth.verify(dg15: BcFixtures.bytes("rsaSha256Dg15"), challenge: challenge, response: BcFixtures.bytes("rsaSha256Sig"), signatureAlgorithmOid: nil)
        XCTAssertEqual(r.check, .pass, r.detail ?? "")
        XCTAssertEqual(r.digest, "SHA-256")
    }

    func testRsaWithWrongChallengeFails() {
        let r = ActiveAuth.verify(dg15: BcFixtures.bytes("rsaSha1Dg15"), challenge: challenge.reversed(), response: BcFixtures.bytes("rsaSha1Sig"), signatureAlgorithmOid: nil)
        XCTAssertEqual(r.check, .fail)
    }

    func testRsaWithOtherKeyFails() {
        let r = ActiveAuth.verify(dg15: BcFixtures.bytes("rsaSha256Dg15"), challenge: challenge, response: BcFixtures.bytes("rsaSha1Sig"), signatureAlgorithmOid: nil)
        XCTAssertEqual(r.check, .fail)
    }

    func testBrainpoolEcdsaPlainVerifies() {
        let r = ActiveAuth.verify(dg15: BcFixtures.bytes("ecDg15"), challenge: challenge, response: BcFixtures.bytes("ecSig"), signatureAlgorithmOid: "0.4.0.127.0.7.1.1.4.1.3")
        XCTAssertEqual(r.check, .pass, r.detail ?? "")
        XCTAssertEqual(r.algorithm, "ECDSA (plain)")
    }

    func testEcdsaWithOtherKeyFails() {
        let r = ActiveAuth.verify(dg15: BcFixtures.bytes("ecOtherDg15"), challenge: challenge, response: BcFixtures.bytes("ecSig"), signatureAlgorithmOid: "1.2.840.10045.4.3.2")
        XCTAssertEqual(r.check, .fail)
    }

    func testEcdsaWithWrongChallengeFails() {
        let r = ActiveAuth.verify(dg15: BcFixtures.bytes("ecDg15"), challenge: [UInt8](repeating: 0, count: 8), response: BcFixtures.bytes("ecSig"), signatureAlgorithmOid: nil)
        XCTAssertEqual(r.check, .fail)
    }
}

final class PassiveAuthAttackTests: XCTestCase {
    let dg1 = BcFixtures.bytes("dg1")
    let dg2 = BcFixtures.bytes("dg2")

    /// A CSCA of XX (trusted) signs a DSC whose issuer name claims Utopia's CSCA: the key
    /// identifiers link it and its signature verifies, but XX does not speak for Utopia.
    func testForeignCscaCannotVouchForAnotherCountry() {
        let r = PassiveAuth.verify(sod: BcFixtures.bytes("foreignSod"), dataGroups: [1: dg1, 2: dg2], anchors: [BcFixtures.cert("foreignCsca")])
        XCTAssertEqual(r.sodSignature, .pass)
        XCTAssertEqual(r.cscaChain, .fail)
        XCTAssertTrue(r.errors.contains { $0.contains("issuer country UT") && $0.contains("CSCA of XX") }, "\(r.errors)")
    }

    func testAnchorWhoseKeyUsageForbidsCertificateSigningIsIgnored() {
        let r = PassiveAuth.verify(sod: BcFixtures.bytes("sod"), dataGroups: [1: dg1, 2: dg2], anchors: [BcFixtures.cert("noCertSignCsca")])
        XCTAssertEqual(r.cscaChain, .unknown)
    }

    func testSignedContentOfAnotherTypeIsNotAnSod() {
        let r = PassiveAuth.verify(sod: BcFixtures.bytes("dataContentSod"), dataGroups: [1: dg1, 2: dg2], anchors: [BcFixtures.cert("csca")])
        XCTAssertEqual(r.overall, .fail)
        XCTAssertTrue(r.errors.contains { $0.contains("not an LDSSecurityObject") }, "\(r.errors)")
    }

    /// EF.SOD, DG1 and DG2 copied onto a blank card that answers "file not found" for DG15:
    /// every signature verifies, and the withheld file is what gives the clone away.
    func testCloneThatHidesDg15IsCaught() {
        let read = [1: dg1, 2: dg2]
        let pa = PassiveAuth.verify(sod: BcFixtures.bytes("dg15Sod"), dataGroups: read, anchors: [BcFixtures.cert("csca")])
        XCTAssertEqual(pa.overall, .pass)
        let report = ReadReport(accessProtocol: "BAC", paceNote: nil, cardAccess: nil, sod: BcFixtures.bytes("dg15Sod"), dataGroups: read,
                                notRead: [15: "File not found"], passive: pa, chipAuth: ChipAuthOutcome(.skipped, "No DG14"),
                                activeAuth: nil, tagInfo: [], millis: 0, log: [])
        XCTAssertEqual(report.withheldKeyFiles, [15])
        XCTAssertEqual(report.chipGenuine, .fail)
        XCTAssertEqual(ReportModel.verdict(report, userAnchor: false).check, .fail)
    }
}

final class SyntheticMasterListTests: XCTestCase {
    func testPinnedListIsTrusted() throws {
        let ml = try MasterList.parse(BcFixtures.bytes("ml"), pinnedRoots: [BcFixtures.all["mlPin"]!])
        XCTAssertTrue(ml.signatureValid)
        XCTAssertTrue(ml.signerTrusted)
        XCTAssertEqual(ml.countries(), ["DE", "FR"])
    }

    func testPinnedSignatureOverOtherContentIsNotAMasterList() throws {
        let ml = try MasterList.parse(BcFixtures.bytes("dataContentMl"), pinnedRoots: [BcFixtures.all["mlPin"]!])
        XCTAssertTrue(ml.signatureValid)
        XCTAssertFalse(ml.signerTrusted)
    }
}

final class ActiveAuthPaddingTests: XCTestCase {
    func testIso9796PaddingIsValidated() {
        XCTAssertEqual(ActiveAuth.paddingEnd([0x6A, 0x01, 0x02]), 1)
        XCTAssertEqual(ActiveAuth.paddingEnd([0x6B, 0xBB, 0xBB, 0xBA, 0x01]), 4)
        XCTAssertEqual(ActiveAuth.paddingEnd([0x6B, 0xBA, 0x01]), 2)
        XCTAssertNil(ActiveAuth.paddingEnd([0x6B, 0xBB, 0x00, 0xBA, 0x01]))
        XCTAssertNil(ActiveAuth.paddingEnd([0x6B, 0xBB, 0xBB]))
        XCTAssertNil(ActiveAuth.paddingEnd([0x6C, 0x01]))
    }
}

final class VerdictTests: XCTestCase {
    private func decide(passive: Check = .pass, chip: Check = .pass, user: Bool = false, test: Bool = false,
                        foreign: Bool = false, expired: Bool = false) -> Verdict.Outcome {
        Verdict.decide(passive: passive, chipGenuine: chip, userAnchor: user, testPki: test, foreignSigner: foreign, expired: expired)
    }

    func testGreenOnlyWhenEverythingIsProven() {
        XCTAssertEqual(decide(), .init(check: .pass, reason: .none))
        // Passive Authentication alone cannot tell a clone from the original.
        XCTAssertEqual(decide(chip: .unknown), .init(check: .unknown, reason: .noCloneCheck))
    }

    func testFailuresWin() {
        XCTAssertEqual(decide(passive: .fail).check, .fail)
        XCTAssertEqual(decide(chip: .fail, test: true).check, .fail)
    }

    func testWarningsAreRankedByImportance() {
        XCTAssertEqual(decide(chip: .unknown, test: true, foreign: true).reason, .testPki)
        XCTAssertEqual(decide(user: true, foreign: true).reason, .foreignSigner)
        XCTAssertEqual(decide(user: true, expired: true).reason, .userAnchor)
        XCTAssertEqual(decide(passive: .unknown, chip: .unknown).reason, .issuerUnverified)
        XCTAssertEqual(decide(chip: .unknown, expired: true).reason, .noCloneCheck)
        XCTAssertEqual(decide(expired: true), .init(check: .unknown, reason: .expired))
    }

    func testWithheldKeyFiles() {
        XCTAssertEqual(Verdict.withheld(listedInSod: [1, 2, 14, 15], read: [1, 2]), [14, 15])
        XCTAssertEqual(Verdict.withheld(listedInSod: [1, 2], read: [1, 2]), [])
        XCTAssertEqual(Verdict.chipGenuine(chipAuth: .skipped, activeAuth: nil, withheld: [15]), .fail)
        XCTAssertEqual(Verdict.chipGenuine(chipAuth: .skipped, activeAuth: nil, withheld: []), .unknown)
        XCTAssertEqual(Verdict.chipGenuine(chipAuth: .pass, activeAuth: nil, withheld: [15]), .pass)
    }

    func testExpiryIsInclusiveOfTheLastDay() {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(identifier: "UTC")!
        let today = cal.date(from: DateComponents(year: 2026, month: 12, day: 6, hour: 15))!
        XCTAssertFalse(Verdict.isExpired("261206", today: today, calendar: cal))
        XCTAssertTrue(Verdict.isExpired("261205", today: today, calendar: cal))
        XCTAssertFalse(Verdict.isExpired("361231", today: today, calendar: cal))
        XCTAssertFalse(Verdict.isExpired("26<<06", today: today, calendar: cal))
        XCTAssertFalse(Verdict.isExpired("261332", today: today, calendar: cal))
    }
}
