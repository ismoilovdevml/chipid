import XCTest
@testable import NFCPassportReader

final class ProtectedResponseTests: XCTestCase {
    private func hex(_ s: String) -> [UInt8] { hexRepToBin(s) }

    // ICAO Doc 9303 part 11, appendix D.4 (BAC worked example, 3DES secure messaging).
    private let desKsMac = "F1CB1F1FB5ADF208806B89DC579DC1F8"

    func testIcaoSelectResponseVerifies() throws {
        let r = try ProtectedResponse.open(hex("990290008E08FA855A5D4C50A8ED9000"), paddedSSC: hex("887022120C06C228"),
                                           ksmac: hex(desKsMac), algorithm: .DES)
        XCTAssertEqual(r, .init(encrypted: [], sw1: 0x90, sw2: 0x00))
    }

    func testIcaoReadBinaryResponseVerifies() throws {
        let r = try ProtectedResponse.open(hex("8709019FF0EC34F9922651990290008E08AD55CC17140B2DED9000"), paddedSSC: hex("887022120C06C22A"),
                                           ksmac: hex(desKsMac), algorithm: .DES)
        XCTAssertEqual(r.encrypted, hex("9FF0EC34F9922651"))
    }

    func testIcaoResponseWithWrongSscIsRejected() {
        XCTAssertThrowsError(try ProtectedResponse.open(hex("990290008E08FA855A5D4C50A8ED9000"), paddedSSC: hex("887022120C06C229"),
                                                        ksmac: hex(desKsMac), algorithm: .DES))
    }

    // AES: upstream compared the received MAC with itself, so these were accepted.
    private let aesKsMac = [UInt8](repeating: 0x2B, count: 16)
    private let aesSsc = [UInt8](repeating: 0, count: 15) + [0x05]

    private func aesResponse(do87: [UInt8] = [0x87, 0x11, 0x01] + [UInt8](repeating: 0xAA, count: 16)) -> [UInt8] {
        let do99: [UInt8] = [0x99, 0x02, 0x90, 0x00]
        let cc = Array(mac(algoName: .AES, key: aesKsMac, msg: pad(aesSsc + do87 + do99, blockSize: 16)).prefix(8))
        return do87 + do99 + [0x8E, 0x08] + cc + [0x90, 0x00]
    }

    func testAesResponseWithCorrectMacVerifies() throws {
        let r = try ProtectedResponse.open(aesResponse(), paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES)
        XCTAssertEqual(r.encrypted, [UInt8](repeating: 0xAA, count: 16))
        XCTAssertEqual(r.sw1, 0x90)
    }

    func testAesResponseWithWrongMacIsRejected() {
        var bad = aesResponse()
        bad[bad.count - 3] ^= 0x01 // last MAC byte
        XCTAssertThrowsError(try ProtectedResponse.open(bad, paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES))
    }

    func testAesResponseWithTamperedDataIsRejected() {
        var bad = aesResponse()
        bad[5] ^= 0x01 // inside DO'87'
        XCTAssertThrowsError(try ProtectedResponse.open(bad, paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES))
    }

    func testShortMacIsRejected() {
        let ok = aesResponse()
        // Same response with DO'8E' cut to 4 bytes.
        let cut = Array(ok[0..<(ok.count - 12)]) + [0x8E, 0x04] + Array(ok[(ok.count - 10)..<(ok.count - 6)]) + [0x90, 0x00]
        XCTAssertThrowsError(try ProtectedResponse.open(cut, paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES))
    }

    func testMissingStatusOrMacIsRejected() {
        XCTAssertThrowsError(try ProtectedResponse.open([0x90, 0x00], paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES))
        XCTAssertThrowsError(try ProtectedResponse.open([0x99, 0x02, 0x90, 0x00, 0x90, 0x00], paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES))
        XCTAssertThrowsError(try ProtectedResponse.open([0x98, 0x02, 0x90, 0x00, 0x8E, 0x08] + [UInt8](repeating: 0, count: 8) + [0x90, 0x00],
                                                        paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES))
    }

    func testTruncatedObjectsThrowInsteadOfCrashing() {
        let ok = aesResponse()
        for n in 0..<ok.count {
            XCTAssertThrowsError(try ProtectedResponse.open(Array(ok.prefix(n)), paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES), "prefix \(n)")
        }
        XCTAssertThrowsError(try ProtectedResponse.open([0x87, 0x82, 0xFF], paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES))
        XCTAssertThrowsError(try ProtectedResponse.open([0x87, 0x7F, 0x01, 0x00], paddedSSC: aesSsc, ksmac: aesKsMac, algorithm: .AES))
    }
}
