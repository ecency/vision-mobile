import EcencyCore
import Foundation
import Sentry

/// Sentry as RN App.tsx sets it up, with the DSN the shared `CrashDsn` picks (RN's project unless `ecency.sentryDsn`,
/// written by the "Build secrets" phase, names another or "off"): no default PII, 5% of sessions traced (issue #3571) with
/// no network, file or database spans, no list of the requests made before an error, no session replay, errors at
/// Sentry's default sample rate (all), the release `<bundle id>@<version>+<build>` with the build number as dist (RN's
/// CI naming). Every event and breadcrumb goes through the shared `CrashScrubber`; RN's benign errors are dropped.
/// Without a DSN nothing starts.
enum CrashReporting {
    private(set) static var started = false

    static func start(dsn: String, bundleId: String, version: String, build: String, debug: Bool) {
        guard !dsn.isEmpty, !started else { return }
        SentrySDK.start { configure($0, dsn: dsn, bundleId: bundleId, version: version, build: build, debug: debug) }
        started = true
    }

    static func configure(_ o: Options, dsn: String, bundleId: String, version: String, build: String, debug: Bool) {
        o.dsn = dsn
        o.releaseName = release(bundleId: bundleId, version: version, build: build)
        o.dist = build
        o.environment = environment(debug: debug, build: build)
        // RN sendDefaultPii: false; replays only in development builds, as RN
        o.sendDefaultPii = false
        // performance data (app starts, slow and frozen frames, screen loads) at a low rate; spans that carry
        // URLs, file paths or queries are never recorded
        o.tracesSampleRate = NSNumber(value: tracesSampleRate)
        o.enableNetworkTracking = false
        // on by default, also without the tracking: the address of every request, with account names and searches
        o.enableNetworkBreadcrumbs = false
        o.enableFileIOTracing = false
        o.enableCoreDataTracing = false
        o.beforeSendSpan = { span in
            guard let description = spanDescription(op: span.operation, description: span.spanDescription) else { return nil }
            span.spanDescription = description
            return span
        }
        o.sessionReplay.sessionSampleRate = 0
        o.sessionReplay.onErrorSampleRate = 0
        o.attachScreenshot = false
        o.attachViewHierarchy = false
        // on by default: the trail and the traces of a tapped control would carry its identifier, which can hold a name
        o.reportAccessibilityIdentifier = false
        // RN does not turn failed HTTP answers into events
        o.enableCaptureFailedRequests = false
        o.beforeSend = { event in beforeSend(event) }
        o.beforeBreadcrumb = { crumb in scrub(crumb) }
    }

    static func release(bundleId: String, version: String, build: String) -> String { "\(bundleId)@\(version)+\(build)" }

    /// A release built without CI's build number (project.yml's `CURRENT_PROJECT_VERSION` "1": a laptop, a simulator)
    /// is not the testers' production (#3704); CI passes the Unix time.
    static func environment(debug: Bool, build: String) -> String {
        if debug { return "debug" }
        return build == localBuild ? "development" : "production"
    }

    static let localBuild = "1"

    static let tracesSampleRate = 0.05

    /// The app could not start (no environment, so no shared reports yet): the error goes to Sentry as it is, through
    /// `beforeSend` like every event.
    static func captureStartFailure(_ error: Error) {
        guard started else { return }
        SentrySDK.capture(event: startFailureEvent(error))
    }

    /// The event built here from the error's type, domain and code and its scrubbed message, never the bridged
    /// NSError itself (Sentry would put its userInfo, the Kotlin exception included, into the mechanism).
    static func startFailureEvent(_ error: Error) -> Event {
        let ns = error as NSError
        let kotlin = ns.userInfo["KotlinException"] as? KotlinThrowable
        let type = kotlin.map { String(describing: Swift.type(of: $0)) } ?? String(describing: Swift.type(of: error))
        let message = kotlin?.message ?? "\(ns.domain) \(ns.code)"
        let report = CrashReport(
            type: type,
            message: ErrorReports.shared.withoutPlaces(text: scrubber.scrub(text: message) ?? ""),
            tags: ["where": "app.start"],
            fingerprint: ["start", type],
            contextName: "",
            context: [:],
            isMessage: false,
            level: "error"
        )
        return Reporter.event(report)
    }

    /// What the launch's install check did with stored entries that had no mark of an earlier run (README "Secure
    /// storage"): it can run before there are shared reports, so this goes straight to Sentry too.
    static func captureInstallFinding(_ finding: InstallFinding) {
        guard started else { return }
        SentrySDK.capture(event: installFindingEvent(finding))
    }

    /// A removal is a count (a reinstall is nothing unusual); entries that outlived every mark are worth a look.
    static func installFindingEvent(_ finding: InstallFinding) -> Event {
        let removed = finding == .wiped
        return Reporter.event(CrashReport(
            type: "InstallCheck",
            message: removed ? "install check: an earlier installation's entries removed" : "install check: no mark left, entries kept",
            tags: ["where": "secureStore.install"],
            fingerprint: ["secureStore.install", finding.name],
            contextName: "",
            context: [:],
            isMessage: true,
            level: removed ? "info" : "warning"
        ))
    }

    /// A span's description to send, or nil to drop the span: network, file and database spans never go (their
    /// descriptions are URLs, paths and queries, and transactions skip `beforeSend`); the rest is scrubbed.
    static func spanDescription(op: String, description: String?) -> String?? {
        if ["http", "file", "db"].contains(where: { op.hasPrefix($0) }) { return nil }
        return .some(scrubber.scrub(text: description))
    }

    private static var scrubber: CrashScrubber { CrashScrubber.shared }

    /// RN `beforeSend`: benign errors dropped, then every text scrubbed. Nothing here can throw (the shared scrubber
    /// is total and returns its placeholder when it fails).
    static func beforeSend(_ event: Event) -> Event? {
        if (event.exceptions ?? []).contains(where: { scrubber.shouldDrop(type: $0.type, message: $0.value) }) { return nil }
        if let m = event.message {
            let scrubbed = SentryMessage(formatted: scrubber.scrub(text: m.formatted) ?? "")
            scrubbed.message = scrubber.scrub(text: m.message)
            event.message = scrubbed
        }
        event.exceptions?.forEach { e in
            e.value = scrubber.scrubFailure(text: e.value) ?? ""
            // a captured NSError puts its description and userInfo (a Kotlin exception's text) into the mechanism
            if let mechanism = e.mechanism {
                mechanism.desc = scrubber.scrubFailure(text: mechanism.desc)
                mechanism.data = nil
            }
        }
        // handled reports group by a fingerprint that holds a normalised message: it is scrubbed like every text
        if let fingerprint = event.fingerprint { event.fingerprint = fingerprint.map { scrubber.scrub(text: $0) ?? "" } }
        event.breadcrumbs = event.breadcrumbs?.map(scrub)
        if let extra = event.extra { event.extra = deep(extra, depth: 0) }
        // named contexts (the iap context carries the store's own messages)
        if let context = event.context { event.context = context.mapValues { deep($0, depth: 0) } }
        if let tags = event.tags { event.tags = Dictionary(uniqueKeysWithValues: tags.map { ($0.key, scrubber.scrubValue(key: $0.key, value: $0.value) ?? "") }) }
        if let request = event.request {
            request.url = scrubber.scrub(text: request.url)
            request.queryString = scrubber.scrub(text: request.queryString)
            request.headers = nil
            request.cookies = nil
            // the Cocoa SDK keeps no request body (only its size); that goes too
            request.bodySize = nil
        }
        event.user = nil
        return event
    }

    /// RN `redactBreadcrumb`.
    static func scrub(_ crumb: Breadcrumb) -> Breadcrumb {
        crumb.message = scrubber.scrub(text: crumb.message)
        if var data = crumb.data {
            // the SDK notes each screen by its class and its title: a post's, or a person's name
            if crumb.category == "ui.lifecycle" { data["title"] = nil }
            // and each tapped control: only its kind goes, never its identifier, its label or UIKit's description of
            // it, which can hold an account's name or a typed text
            if crumb.category == "touch" { data = (data["view"] as? String).map { ["view": viewKind($0)] } ?? [:] }
            crumb.data = deep(data, depth: 0)
        }
        return crumb
    }

    /// The class in UIKit's description of a view (`<UIButton: 0x1; frame = ...; text = '...'>`).
    private static func viewKind(_ description: String) -> String {
        String(description.drop { $0 == "<" }.prefix { $0 != ":" && $0 != ";" })
    }

    /// RN `redactDeep` (depth 6).
    static func deep(_ dict: [String: Any], depth: Int) -> [String: Any] {
        var out: [String: Any] = [:]
        for (k, v) in dict { if let value = deep(key: k, value: v, depth: depth) { out[k] = value } }
        return out
    }

    private static func deep(key: String, value: Any, depth: Int) -> Any? {
        if depth > Int(CrashScrubber.shared.MAX_DEPTH) { return nil }
        switch value {
        case let s as String: return scrubber.scrubValue(key: key, value: s) ?? ""
        case let d as [String: Any]: return deep(d, depth: depth + 1)
        case let a as [Any]: return a.compactMap { deep(key: key, value: $0, depth: depth + 1) }
        case is NSNumber, is Bool, is Int, is Double: return value
        default: return scrubber.scrubValue(key: key, value: String(describing: value)) ?? ""
        }
    }

    /// What the shared code reports, as Sentry events (RN captureException / captureMessage / addBreadcrumb).
    final class Reporter: NSObject, CrashReporter {
        func capture(report: CrashReport) {
            guard CrashReporting.started else { return }
            SentrySDK.capture(event: Reporter.event(report))
        }

        func breadcrumb(category: String, message: String, data: [String: String]) {
            guard CrashReporting.started else { return }
            let crumb = Breadcrumb(level: .info, category: category)
            crumb.message = message
            crumb.data = data
            SentrySDK.addBreadcrumb(crumb)
        }

        static func event(_ report: CrashReport) -> Event {
            // "info": counts such as rc-shortfall (#3727), never an error alert
            let event = Event(level: report.level == "warning" ? .warning : report.level == "info" ? .info : .error)
            if report.isMessage {
                event.message = SentryMessage(formatted: report.message)
            } else {
                let e = Exception(value: report.message, type: report.type)
                e.module = "com.ecency.core"
                event.exceptions = [e]
            }
            if !report.fingerprint.isEmpty { event.fingerprint = report.fingerprint }
            event.tags = report.tags
            if !report.contextName.isEmpty { event.context = [report.contextName: report.context] }
            return event
        }
    }
}

/// Handled and quiet failures to Sentry through the shared `ErrorReports` (README "Crash reporting"), for errors a Swift
/// `catch` gets: a Kotlin exception goes as itself, a Swift error by its type, domain and code. A cancellation is never
/// reported. `where` is a short stable `area.action` name, never built from user data.
enum Reports {
    /// A failure the screen shows (an alert, an error text).
    static func handled(_ error: Error, where: String) { send(error, where: `where`, quiet: false) }

    /// A failure the app swallows on purpose: a warning.
    static func quiet(_ error: Error, where: String) { send(error, where: `where`, quiet: true) }

    private static func send(_ error: Error, where: String, quiet: Bool) {
        if error is CancellationError { return }
        let ns = error as NSError
        if let throwable = ns.userInfo["KotlinException"] as? KotlinThrowable {
            if quiet {
                ErrorReports.shared.quiet(e: throwable, where: `where`)
            } else {
                _ = AppError.companion.from(error: throwable, where: `where`)
            }
            return
        }
        if ns.domain == NSURLErrorDomain && ns.code == NSURLErrorCancelled { return }
        let stack = Thread.callStackSymbols.prefix(Int(ErrorReports.shared.STACK_LINES)).joined(separator: "\n")
        ErrorReports.shared.foreign(
            type: String(describing: type(of: error)),
            code: "\(ns.domain) \(ns.code)",
            message: ns.localizedDescription,
            stack: stack,
            where: `where`,
            quiet: quiet,
            network: isNetwork(ns)
        )
    }

    /// No connection, as the shared `ErrorKind.NETWORK`: the URL loading system's offline and timeout codes.
    static func isNetwork(_ ns: NSError) -> Bool {
        guard ns.domain == NSURLErrorDomain else { return false }
        return [
            NSURLErrorNotConnectedToInternet, NSURLErrorTimedOut, NSURLErrorNetworkConnectionLost,
            NSURLErrorCannotFindHost, NSURLErrorCannotConnectToHost, NSURLErrorDNSLookupFailed,
            NSURLErrorInternationalRoamingOff, NSURLErrorDataNotAllowed, NSURLErrorSecureConnectionFailed,
        ].contains(ns.code)
    }
}
