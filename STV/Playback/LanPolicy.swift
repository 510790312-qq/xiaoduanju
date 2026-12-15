import Foundation

/// Lightweight address safety policy for loopback/private ranges during media playback.
/// `lan`: nil = no policy, false = public addresses only, true = LAN allowed as well.
enum LanPolicy {
    static let message = "不允许访问局域网地址"
    static let device = "不允许访问本机地址"
    static let unsupported = "不支持的播放地址"
    private static let closed: Set<String> = ["file", "fd", "fdclose", "memory", "hex", "edl", "lavf", "ffmpeg", "av", "concat", "subfile", "slice", "archive", "mf", "null", "content", "asset"]

    static func refusal(_ address: String, lan: Bool?) -> String? {
        guard let lan else { return nil }
        let scheme = address.split(separator: ":", maxSplits: 1).first.map { String($0).lowercased() } ?? ""
        if scheme == "data" { return nil }
        if !address.contains("://") || closed.contains(scheme) { return unsupported }
        guard let u = URL(string: address), let host = u.host?.lowercased(), !host.isEmpty else { return nil }
        let at = u.port ?? (scheme == "https" ? 443 : 80)
        if isThisDevice(host) { return at > 0 && at == LocalHLSProxy.shared.boundPort ? nil : device }
        if lan { return nil }
        let inside = NetGuard.isIPLiteral(host) ? NetGuard.isBlockedIP(host) : host.hasSuffix(".local") || host.hasSuffix(".lan")
        return inside ? message : nil
    }

    static func check(_ address: String, lan: Bool?) async throws {
        guard let lan else { return }
        if let why = refusal(address, lan: lan) { throw ProviderError.invalid(why) }
        guard let host = URL(string: address)?.host?.lowercased(), !host.isEmpty else { return }
        if NetGuard.isIPLiteral(host) || isThisDevice(host) { return }
        if !lan && NetGuard.resolvesToBlocked(host) {
            throw ProviderError.invalid(message)
        }
    }

    private static func isThisDevice(_ host: String) -> Bool {
        host == "localhost" || host.hasSuffix(".localhost") || host == "127.0.0.1" || host == "::1" || host == "0.0.0.0"
    }

    static func redirect(_ next: URLRequest, lan: Bool?, _ done: @escaping (URLRequest?) -> Void) {
        guard lan != nil, let address = next.url?.absoluteString else { return done(next) }
        Task { done((try? await check(address, lan: lan)) == nil ? nil : next) }
    }

    final class Redirects: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        private let lan: Bool?
        init(_ lan: Bool?) { self.lan = lan }
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            LanPolicy.redirect(request, lan: lan, completionHandler)
        }
    }
}
