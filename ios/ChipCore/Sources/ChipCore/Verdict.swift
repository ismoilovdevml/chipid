import Foundation

/// The headline answer on the result screen, decided from the individual checks. Kept here, away
/// from the UI, so the rules are unit-tested and the same on iOS and Android (core/Verdict.kt).
public enum Verdict {
    /// Why a document that did not fail is still not shown as plainly genuine.
    public enum Reason: Sendable { case none, testPki, foreignSigner, userAnchor, issuerUnverified, noCloneCheck, expired }

    public struct Outcome: Equatable, Sendable {
        public let check: Check
        public let reason: Reason
    }

    /// Data groups that hold the clone-protection keys: DG14 (Chip Authentication), DG15 (Active Authentication).
    static let keyFiles = [14, 15]

    /// DG14/DG15 that EF.SOD lists but the chip did not hand over. A genuine chip always serves them
    /// once access control succeeded; a clone that copied EF.SOD but cannot answer CA/AA hides them.
    public static func withheld<A: Collection, B: Collection>(listedInSod: A, read: B) -> [Int] where A.Element == Int, B.Element == Int {
        keyFiles.filter { listedInSod.contains($0) && !read.contains($0) }
    }

    /// PASS only when Chip or Active Authentication proved the chip holds a private key that cannot be
    /// copied. A withheld key file counts as a failed check, not as "not offered".
    public static func chipGenuine(chipAuth: Check, activeAuth: Check?, withheld: [Int]) -> Check {
        if chipAuth == .pass || activeAuth == .pass { return .pass }
        if !withheld.isEmpty || chipAuth == .fail || activeAuth == .fail { return .fail }
        return .unknown
    }

    /// MRZ expiry YYMMDD (always 20YY, as on the result screen); valid through that day.
    public static func isExpired(_ yymmdd: String, today: Date = Date(), calendar: Calendar = .current) -> Bool {
        guard yymmdd.count == 6, yymmdd.allSatisfy(\.isASCIIDigit),
              let yy = Int(yymmdd.prefix(2)), let mm = Int(yymmdd.dropFirst(2).prefix(2)), let dd = Int(yymmdd.suffix(2)) else { return false }
        let parts = DateComponents(year: 2000 + yy, month: mm, day: dd)
        guard parts.isValidDate(in: calendar), let expiry = calendar.date(from: parts) else { return false }
        return calendar.startOfDay(for: today) > expiry
    }

    /// Green only if the data is signed by a trusted state CSCA from the verified list, the chip proved
    /// it is not a clone, and the document is still valid. Anything else that did not fail is amber,
    /// with the most important reason first.
    public static func decide(passive: Check, chipGenuine: Check, userAnchor: Bool, testPki: Bool,
                              foreignSigner: Bool, expired: Bool) -> Outcome {
        if passive == .fail || chipGenuine == .fail { return Outcome(check: .fail, reason: .none) }
        if testPki { return Outcome(check: .unknown, reason: .testPki) }
        if foreignSigner { return Outcome(check: .unknown, reason: .foreignSigner) }
        if userAnchor { return Outcome(check: .unknown, reason: .userAnchor) }
        if passive != .pass { return Outcome(check: .unknown, reason: .issuerUnverified) }
        if chipGenuine != .pass { return Outcome(check: .unknown, reason: .noCloneCheck) }
        if expired { return Outcome(check: .unknown, reason: .expired) }
        return Outcome(check: .pass, reason: .none)
    }
}
