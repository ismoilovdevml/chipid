# ChipID changes to NFCPassportReader

Vendored from https://github.com/AndyQ/NFCPassportReader at 2.3.3 (commit 6e37f1a, 2026-07-28), MIT licence (LICENSE).

- `ChipSession.swift` (new): reading order of the ChipID Android app, returns raw files; verification lives in ChipCore.
- `PACEHandler.swift`: PACE with a card access number (`doPACE(can:)`, key reference 0x02, CAN used as the password without hashing).
- `Logging.swift`: every logger disabled. Upstream logs MRZ keys, session keys and APDUs at debug level.
- `TagReader.swift`: a malformed file header throws instead of crashing (`try!` removed).
- `Package.swift`: upstream tests are not vendored.
- `SecureMessaging.swift`, `ProtectedResponse.swift` (new): response MAC verification. Upstream truncated the *received* MAC
  instead of the computed one for AES (`CCb = CC[0..<8]`), so every AES secure-messaging response was accepted; it also
  read DO'87'/DO'8E' lengths without bounds checks and accepted a response without DO'99'. Responses are now parsed with
  bounds checks, DO'99' and an 8-byte DO'8E' are mandatory, and the MAC must match. Tested on macOS against the
  ICAO 9303-11 appendix D.4 vectors (`swift test`).
- `ChipAuthenticationHandler.swift`: the ephemeral key pair is freed and OpenSSL results are checked (upstream leaked it
  and force-unwrapped).
- `TagReader.swift`: an empty READ BINARY answer throws instead of looping until the session times out.
- `Package.swift`: macOS 13 platform and a test target for the ChipID additions above.
