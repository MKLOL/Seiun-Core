// Copyright © 2026 Manhhao.
// SPDX-License-Identifier: GPL-3.0-or-later

import Foundation

/// An isolated, credential-free JSON POST. Redirects cannot forward a report elsewhere.
public nonisolated enum AnonymousStatsTransport {
    public static let endpoint = URL(string: "https://dragos.games/api/book_sync/v1/stats")!
    public static func handled(_ status: Int?) -> Bool {
        status.map { (200...499).contains($0) && $0 != 408 && $0 != 429 } ?? false
    }

    public static func post(_ body: Data) async throws -> Int {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.httpShouldSetCookies = false
        configuration.timeoutIntervalForRequest = 10
        configuration.timeoutIntervalForResource = 20
        let delegate = PrivateLibraryRequestDelegate()
        let session = URLSession(configuration: configuration, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        var request = URLRequest(url: endpoint)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = body
        let (_, response) = try await session.data(for: request)
        return (response as? HTTPURLResponse)?.statusCode ?? 0
    }
}
