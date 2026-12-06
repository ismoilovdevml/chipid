// ChipID addition (not upstream): parses and authenticates a secure-messaging response APDU
// (ICAO 9303 part 11, 9.8.6). Kept free of CoreNFC so it is unit-tested on macOS.
//
// Upstream compared the received MAC with itself for AES (it truncated the received CC instead of
// the computed one), so any AES response was accepted. Here every object is bounds-checked, DO'99'
// and DO'8E' are mandatory, the MAC must be 8 bytes and must match before anything is returned.

import Foundation

@available(iOS 13, macOS 10.15, *)
enum ProtectedResponse {
    struct Opened: Equatable {
        /// DO'87' value without the 0x01 padding-indicator byte; empty when no data was returned.
        let encrypted: [UInt8]
        let sw1: UInt8
        let sw2: UInt8
    }

    static let macLength = 8

    /// `rapdu`: response data followed by the outer status word (which must already be 9000).
    /// `paddedSSC`: the send sequence counter for this response, padded to the block size.
    static func open(_ rapdu: [UInt8], paddedSSC: [UInt8], ksmac: [UInt8], algorithm: SecureMessagingSupportedAlgorithms) throws -> Opened {
        var offset = 0
        var do87: [UInt8] = []
        var encrypted: [UInt8] = []

        // DO'87': present when data is returned.
        if rapdu.first == 0x87 {
            let (length, lengthBytes) = try berLength(rapdu, at: 1)
            let start = 1 + lengthBytes
            let end = start + length
            guard length >= 1, end <= rapdu.count, rapdu[start] == 0x01 else { throw NFCPassportReaderError.D087Malformed }
            do87 = Array(rapdu[0..<end])
            encrypted = Array(rapdu[(start + 1)..<end])
            offset = end
        }

        // DO'99': processing status, mandatory in every protected response.
        guard offset + 4 <= rapdu.count, rapdu[offset] == 0x99, rapdu[offset + 1] == 0x02 else {
            throw NFCPassportReaderError.MissingMandatoryFields
        }
        let do99 = Array(rapdu[offset..<(offset + 4)])
        offset += 4

        // DO'8E': MAC over SSC || DO'87' || DO'99'.
        guard offset + 2 <= rapdu.count, rapdu[offset] == 0x8E else { throw NFCPassportReaderError.MissingMandatoryFields }
        let ccLength = Int(rapdu[offset + 1])
        // Nothing may follow the MAC except the outer status word.
        guard ccLength == macLength, offset + 2 + ccLength + 2 == rapdu.count else { throw NFCPassportReaderError.InvalidResponseChecksum }
        let received = Array(rapdu[(offset + 2)..<(offset + 2 + ccLength)])

        let blockSize = algorithm == .DES ? 8 : 16
        let computed = Array(mac(algoName: algorithm, key: ksmac, msg: pad(paddedSSC + do87 + do99, blockSize: blockSize)).prefix(macLength))
        guard computed.count == macLength, constantTimeEqual(received, computed) else {
            throw NFCPassportReaderError.InvalidResponseChecksum
        }
        return Opened(encrypted: encrypted, sw1: do99[2], sw2: do99[3])
    }

    /// Definite BER length at `index`: short form, 0x81 or 0x82.
    static func berLength(_ b: [UInt8], at index: Int) throws -> (Int, Int) {
        guard index < b.count else { throw NFCPassportReaderError.CannotDecodeASN1Length }
        let first = b[index]
        if first < 0x80 { return (Int(first), 1) }
        let n = Int(first & 0x7F)
        guard n == 1 || n == 2, index + n < b.count else { throw NFCPassportReaderError.CannotDecodeASN1Length }
        var value = 0
        for i in 1...n { value = (value << 8) | Int(b[index + i]) }
        return (value, 1 + n)
    }

    private static func constantTimeEqual(_ a: [UInt8], _ b: [UInt8]) -> Bool {
        guard a.count == b.count else { return false }
        var diff: UInt8 = 0
        for i in a.indices { diff |= a[i] ^ b[i] }
        return diff == 0
    }
}
