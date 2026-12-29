import EcencyCore
import Security
import XCTest
@testable import EcencyApp

/// Round trips through the real Keychain of the simulator, hosted by the app.
final class KeychainSecureStoreTests: XCTestCase {
    private let serviceA = "app.esteem.mobile.ios.test.a"
    private let serviceB = "app.esteem.mobile.ios.test.b"

    override func setUpWithError() throws {
        try KeychainSecureStore(service: serviceA).wipe()
        try KeychainSecureStore(service: serviceB).wipe()
    }

    override func tearDownWithError() throws {
        try setUpWithError()
    }

    /// The phone as a start finds it: the app's data folder with what earlier runs left in it, and the settings as this
    /// process reads them (empty in one that was started before the first unlock after a restart, whatever their file holds).
    private final class Phone {
        let home = FileManager.default.temporaryDirectory.appendingPathComponent("install-\(UUID().uuidString)")
        let settings: UserDefaults
        let protectedData = ProtectedDataFlag(true)
        private(set) var findings: [InstallFinding] = []
        private let suite = "app.esteem.mobile.ios.test.\(UUID().uuidString)"

        var library: URL { home.appendingPathComponent("Library") }
        var settingsFile: URL { library.appendingPathComponent("Preferences/test.settings.plist") }
        func markFile(_ store: KeychainSecureStore) -> URL { library.appendingPathComponent("\(store.service).installed") }

        /// [installed]: how long ago the app was installed.
        init(installed: TimeInterval) throws {
            settings = try XCTUnwrap(UserDefaults(suiteName: suite))
            try FileManager.default.createDirectory(at: library.appendingPathComponent("Preferences"), withIntermediateDirectories: true)
            try FileManager.default.setAttributes([.creationDate: Date(timeIntervalSinceNow: -installed)], ofItemAtPath: library.path)
        }

        deinit {
            settings.removePersistentDomain(forName: suite)
            try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: library.path)
            try? FileManager.default.removeItem(at: home)
        }

        /// What the file of the settings holds, whatever this process reads.
        func saveSettings(_ values: [String: Any]) throws {
            try PropertyListSerialization.data(fromPropertyList: values, format: .binary, options: 0).write(to: settingsFile)
        }

        /// The check a start makes; true when it removed something.
        @discardableResult
        func start(_ store: KeychainSecureStore) throws -> Bool {
            try store.wipeIfFreshInstall(install: AppInstall(home: home.path, defaults: settings, domain: "test.settings"),
                                         protectedDataAvailable: { [protectedData] in KotlinBoolean(value: protectedData.value) },
                                         onFinding: { [weak self] in self?.findings.append($0) })
        }
    }

    private let hour: TimeInterval = 3600

    func testStringsAndBytesRoundTripAcrossInstances() throws {
        try KeychainSecureStore(service: serviceA).putString(name: "raw.text", value: "throwaway \u{e9}\u{1F41D}")
        let bytes = KotlinByteArray(size: 300)
        for i in 0..<300 { bytes.set(index: Int32(i), value: Int8(truncatingIfNeeded: i * 7)) }
        try KeychainSecureStore(service: serviceA).put(name: "raw.bytes", value: bytes)
        try KeychainSecureStore(service: serviceA).put(name: "raw.empty", value: KotlinByteArray(size: 0))

        let store = KeychainSecureStore(service: serviceA)
        XCTAssertEqual(try store.getString(name: "raw.text"), "throwaway \u{e9}\u{1F41D}")
        let read = try XCTUnwrap(try store.get(name: "raw.bytes"))
        XCTAssertEqual(read.size, 300)
        for i in 0..<300 { XCTAssertEqual(read.get(index: Int32(i)), Int8(truncatingIfNeeded: i * 7)) }
        XCTAssertEqual(try store.get(name: "raw.empty")?.size, 0)
        XCTAssertNil(try store.get(name: "missing"))
        XCTAssertEqual(try store.names(), ["raw.text", "raw.bytes", "raw.empty"])
    }

    func testOverwriteDeleteAndWipe() throws {
        let store = KeychainSecureStore(service: serviceA)
        try store.putString(name: "a.one", value: "1")
        try store.putString(name: "a.one", value: "2")
        try store.putString(name: "a.two", value: "3")
        XCTAssertEqual(try store.getString(name: "a.one"), "2")
        try store.delete(name: "a.one")
        try store.delete(name: "a.one")
        XCTAssertEqual(try store.names(), ["a.two"])
        try store.wipe()
        XCTAssertEqual(try store.names(), [])
    }

    func testServicesAreIsolated() throws {
        try KeychainSecureStore(service: serviceA).putString(name: "shared.name", value: "dummy-a")
        try KeychainSecureStore(service: serviceB).putString(name: "shared.name", value: "dummy-b")
        try KeychainSecureStore(service: serviceB).wipe()
        XCTAssertEqual(try KeychainSecureStore(service: serviceA).getString(name: "shared.name"), "dummy-a")
        XCTAssertNil(try KeychainSecureStore(service: serviceB).getString(name: "shared.name"))
    }

    /// Items must stay on this device and be readable only after the first unlock.
    func testItemsAreThisDeviceOnlyAfterFirstUnlock() throws {
        try KeychainSecureStore(service: serviceA).putString(name: "raw.text", value: "dummy")
        // Overwriting must keep (or restore) the attribute too.
        try KeychainSecureStore(service: serviceA).putString(name: "raw.text", value: "dummy-2")
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: serviceA,
            kSecAttrAccount as String: "raw.text",
            kSecReturnAttributes as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: CFTypeRef?
        XCTAssertEqual(SecItemCopyMatching(query as CFDictionary, &result), errSecSuccess)
        let attributes = try XCTUnwrap(result as? [String: Any])
        XCTAssertEqual(attributes[kSecAttrAccessible as String] as? String, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
        XCTAssertNotEqual(attributes[kSecAttrSynchronizable as String] as? Bool, true)
    }

    func testDefaultServiceIsScopedToTheBundle() {
        XCTAssertEqual(KeychainSecureStore().service, "app.esteem.mobile.ios.secure")
    }

    func testKeyVaultOverTheKeychain() throws {
        let account = VaultAccount(
            username: "device-test", authType: .postingKey, 
            postingKey: "dummy-posting-wif", activeKey: nil, memoKey: nil, 
            accessToken: "dummy-token", hiveAuthKey: nil, hiveAuthToken: nil, hiveAuthExpiry: 0
        )
        let vault = KeyVault(store: KeychainSecureStore(service: serviceA))
        try vault.save(account: account)
        try vault.setCurrentUsername(username: "device-test")

        let reopened = KeyVault(store: KeychainSecureStore(service: serviceA))
        XCTAssertEqual(try reopened.account(username: "device-test"), account)
        XCTAssertEqual(try reopened.currentUsername(), "device-test")
        XCTAssertFalse(account.description.contains("dummy-posting-wif"))
    }

    func testDebugBuildsHaveBuildSecrets() {
        XCTAssertFalse(BuildSecrets.pinKey.isEmpty)
        XCTAssertFalse(BuildSecrets.defaultPin.isEmpty)
    }

    /// Only SecureStoreException is declared to Swift; any other Kotlin exception would terminate the app.
    func testCallerMistakesNeverCrash() throws {
        let store = KeychainSecureStore(service: serviceA)
        let vault = KeyVault(store: store)
        XCTAssertNil(try vault.account(username: "Upper.Case"))
        XCTAssertNil(try vault.account(username: "../escape"))
        try vault.remove(username: "Upper.Case")
        let bad = VaultAccount(
            username: "Not Valid", authType: .postingKey, 
            postingKey: "dummy", activeKey: nil, memoKey: nil, 
            accessToken: nil, hiveAuthKey: nil, hiveAuthToken: nil, hiveAuthExpiry: 0
        )
        XCTAssertThrowsError(try vault.save(account: bad))
        XCTAssertThrowsError(try vault.setCurrentUsername(username: "nobody-here"))
        XCTAssertThrowsError(try store.put(name: "has space", value: KotlinByteArray(size: 1)))
        XCTAssertEqual(try store.names(), [])
    }

    /// Installed again after an uninstall: what the earlier installation stored goes, once, and is reported.
    func testAReinstallRemovesTheEarlierInstallationsEntriesOnce() throws {
        let store = KeychainSecureStore(service: serviceA)
        try store.putString(name: "left.over", value: "dummy-previous-install")
        let phone = try Phone(installed: -hour) // after that entry was written
        XCTAssertTrue(try phone.start(store))
        XCTAssertEqual(try store.names(), [])
        XCTAssertEqual(phone.findings, [.wiped])
        try store.putString(name: "this.install", value: "dummy")
        XCTAssertFalse(try phone.start(store))
        XCTAssertEqual(try store.names(), ["this.install"])
        XCTAssertEqual(phone.findings, [.wiped])
    }

    /// A first installation, and the update from the RN app (which kept nothing in the Keychain): nothing is there to remove,
    /// and what the first run stores is still there at the next start, also when its settings read as empty.
    func testAFirstRunHasNothingToRemoveAndTheNextStartKeepsWhatItStored() throws {
        for settings in [nil, ["AppleLanguages": ["en-US"], "RCTI18nUtil_allowRTL": true] as [String: Any]?] {
            let store = KeychainSecureStore(service: serviceA)
            try store.wipe()
            let phone = try Phone(installed: 0)
            if let settings { try phone.saveSettings(settings) }
            XCTAssertFalse(try phone.start(store), "nothing was removed")
            XCTAssertTrue(FileManager.default.fileExists(atPath: phone.markFile(store).path))
            XCTAssertTrue(phone.settings.bool(forKey: "\(serviceA).installed"), "the mark the versions before read")
            try store.putString(name: "account.imported", value: "dummy")
            phone.settings.removeObject(forKey: "\(serviceA).installed")
            XCTAssertFalse(try phone.start(store))
            XCTAssertEqual(try store.names(), ["account.imported"])
            XCTAssertEqual(phone.findings, [])
        }
    }

    /// A start before the first unlock after a restart reads the settings as empty, and the same process may go on doing so
    /// after the unlock. Any trace of an earlier run keeps every account, and so does one that cannot be read.
    func testAStartBeforeTheFirstUnlockNeverTakesAnInstalledAppForANewOne() throws {
        let mark = "\(serviceA).installed"
        // what is left, what the check reports, whether the folder takes a mark
        let traces: [(String, InstallFinding?, Bool, (Phone, KeychainSecureStore) throws -> Void)] = [
            ("the settings hold the mark", nil, true, { phone, _ in phone.settings.set(true, forKey: mark) }),
            ("only the settings' file holds the mark", nil, true, { phone, _ in try phone.saveSettings([mark: true, "themeMode": "dark"]) }),
            ("the mark's own file", nil, true, { phone, store in try Data().write(to: phone.markFile(store)) }),
            ("the settings' file cannot be read", nil, true, { phone, _ in
                try phone.saveSettings([mark: true])
                try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: phone.settingsFile.path)
            }),
            ("the settings' file is damaged", nil, true, { phone, _ in try Data("damaged".utf8).write(to: phone.settingsFile) }),
            ("the folder cannot be looked into", nil, false, { phone, _ in try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: phone.library.path) }),
            ("no trace, but the entries are younger than the installation", .keptUnmarked, true, { phone, _ in try phone.saveSettings(["themeMode": "dark"]) }),
            ("no trace, and the folder does not say when it was made", .keptUnmarked, false, { phone, _ in try FileManager.default.removeItem(at: phone.library) }),
        ]
        for (what, finding, takesMark, prepare) in traces {
            let store = KeychainSecureStore(service: serviceA)
            try store.wipe()
            try store.putString(name: "account.kept", value: "dummy-this-install")
            let phone = try Phone(installed: hour)
            try prepare(phone, store)
            phone.protectedData.value = false
            XCTAssertFalse(try phone.start(store), what)
            XCTAssertTrue(store.installCheckPending(), what)
            XCTAssertThrowsError(try store.get(name: "account.kept"), what)
            // the first unlock, in the same process
            phone.protectedData.value = true
            XCTAssertFalse(try store.runPendingInstallCheck(), what)
            XCTAssertEqual(try store.getString(name: "account.kept"), "dummy-this-install", what)
            XCTAssertEqual(phone.findings, finding.map { [$0] } ?? [], what)
            // the next start has both marks to go by, whichever one was left; a folder that takes none stops nothing
            XCTAssertTrue(phone.settings.bool(forKey: mark), what)
            try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: phone.library.path)
            XCTAssertEqual(FileManager.default.fileExists(atPath: phone.markFile(store).path), takesMark, what)
        }
    }

    /// The entry written last decides: one that is younger than the installation keeps the older ones too.
    func testOneEntryOfThisInstallationKeepsThemAll() throws {
        let store = KeychainSecureStore(service: serviceA)
        try store.putString(name: "account.older", value: "dummy")
        let phone = try Phone(installed: 0)
        try store.putString(name: "account.newer", value: "dummy")
        XCTAssertFalse(try phone.start(store))
        XCTAssertEqual(try store.names(), ["account.older", "account.newer"])
        XCTAssertEqual(phone.findings, [.keptUnmarked])
    }

    /// A phone restored from a backup: its folder is younger than the entries that came back with it, and the mark came too.
    func testARestoredPhoneKeepsItsAccounts() throws {
        let store = KeychainSecureStore(service: serviceA)
        try store.putString(name: "account.kept", value: "dummy")
        let phone = try Phone(installed: -hour)
        try phone.saveSettings(["\(serviceA).installed": true])
        XCTAssertFalse(try phone.start(store))
        XCTAssertEqual(try store.names(), ["account.kept"])
        XCTAssertEqual(phone.findings, [])
    }

    /// The app's own data folder says when it was made, which the check goes by when no mark is left.
    func testTheAppsFolderIsOlderThanWhatItStoresNow() throws {
        let store = KeychainSecureStore(service: serviceA)
        let mark = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask)[0].appendingPathComponent("\(serviceA).installed")
        defer { try? FileManager.default.removeItem(at: mark) }
        try? FileManager.default.removeItem(at: mark)
        try store.putString(name: "account.kept", value: "dummy")
        let settings = try Phone(installed: 0).settings
        var findings: [InstallFinding] = []
        _ = try store.wipeIfFreshInstall(install: AppInstall(home: NSHomeDirectory(), defaults: settings, domain: "test.settings"),
                                         protectedDataAvailable: { KotlinBoolean(value: true) }, onFinding: { findings.append($0) })
        XCTAssertEqual(findings, [.keptUnmarked])
        XCTAssertEqual(try store.names(), ["account.kept"])
        XCTAssertTrue(FileManager.default.fileExists(atPath: mark.path))
    }

    /// Before the first unlock the check cannot run; until it ran, the store reads and writes nothing, so the
    /// previous install's items never reach the lock screen or the session of this process.
    func testPendingInstallCheckBlocksTheVaultUntilProtectedDataIsAvailable() throws {
        let store = KeychainSecureStore(service: serviceA)
        try store.putString(name: "left.over", value: "dummy-previous-install")
        let phone = try Phone(installed: -hour)
        phone.protectedData.value = false
        XCTAssertFalse(try phone.start(store))
        XCTAssertThrowsError(try store.get(name: "left.over"))
        XCTAssertThrowsError(try store.names())
        XCTAssertThrowsError(try store.putString(name: "this.install", value: "dummy"))
        XCTAssertThrowsError(try store.delete(name: "left.over"))
        // another instance over the same service is closed as well
        XCTAssertThrowsError(try KeychainSecureStore(service: serviceA).get(name: "left.over"))
        XCTAssertFalse(try store.runPendingInstallCheck())
        XCTAssertFalse(phone.settings.bool(forKey: "\(serviceA).installed"))
        // after the first unlock the next read runs the check: the previous install's items are gone, the mark is set
        phone.protectedData.value = true
        XCTAssertNil(try store.get(name: "left.over"))
        XCTAssertEqual(phone.findings, [.wiped], "reported also when a read ran the check")
        XCTAssertTrue(phone.settings.bool(forKey: "\(serviceA).installed"))
        XCTAssertEqual(try store.names(), [])
        try store.putString(name: "this.install", value: "dummy")
        XCTAssertEqual(try store.names(), ["this.install"])
    }

    /// TestFlight 11-05: a launch read "protected data unavailable" on a phone that was already unlocked (a prewarmed
    /// launch), and no "became available" notification follows then, so the store stayed closed ("Secure storage is
    /// unavailable", Retry failing the same way). Becoming active reads it again, runs the check and says the store
    /// opened; an update keeps every account.
    func testALaunchThatReadUnavailableOpensTheStoreWhenTheAppBecomesActive() throws {
        // an update: the earlier build set the install mark and stored an account
        let phone = try Phone(installed: hour)
        phone.settings.set(true, forKey: "\(serviceA).installed")
        let store = KeychainSecureStore(service: serviceA)
        try store.putString(name: "account.kept", value: "dummy-this-install")
        let flag = phone.protectedData
        flag.value = false
        XCTAssertFalse(try phone.start(store))
        XCTAssertTrue(store.installCheckPending())
        XCTAssertThrowsError(try store.get(name: "account.kept"))
        let opened = expectation(forNotification: ProtectedDataFlag.storageOpened, object: nil)
        flag.watch { flag.runPendingCheck(store) }
        NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        wait(for: [opened], timeout: 5)
        XCTAssertFalse(store.installCheckPending())
        XCTAssertEqual(try store.getString(name: "account.kept"), "dummy-this-install", "an update never loses its accounts")
    }

    /// While iOS still says protected data is unavailable, a notification neither opens the store nor says it opened.
    func testThePendingCheckStaysClosedWhileProtectedDataIsUnavailable() throws {
        let store = KeychainSecureStore(service: serviceA)
        let phone = try Phone(installed: 0)
        let flag = phone.protectedData
        flag.value = false
        try phone.start(store)
        let opened = expectation(forNotification: ProtectedDataFlag.storageOpened, object: nil)
        opened.isInverted = true
        flag.runPendingCheck(store)
        wait(for: [opened], timeout: 0.5)
        XCTAssertTrue(store.installCheckPending())
        XCTAssertFalse(phone.settings.bool(forKey: "\(serviceA).installed"))
    }

    /// #3647 review: the session and the lock each restart once after the store opened, whichever arrives first (the
    /// opening or a failure still on its way), independently of each other; never while closed, never twice.
    func testFailedStartsRestartOnceEachAfterTheStoreOpened() {
        var r = StorageRecovery()
        // nothing while the store is still closed
        XCTAssertTrue(r.next(closedAtLaunch: true, storeOpen: false, sessionFailed: true, lockFailed: true) == (false, false))
        // the store opened before the lock's failure arrived: the opening finds only the session's
        XCTAssertTrue(r.next(closedAtLaunch: true, storeOpen: true, sessionFailed: true, lockFailed: false) == (true, false))
        // the lock's failure arrives later: it restarts then
        XCTAssertTrue(r.next(closedAtLaunch: true, storeOpen: true, sessionFailed: false, lockFailed: true) == (false, true))
        // failing again for another reason: no loop, Retry is there for that
        XCTAssertTrue(r.next(closedAtLaunch: true, storeOpen: true, sessionFailed: true, lockFailed: true) == (false, false))
        // a launch whose store was never closed restarts nothing by itself
        var normal = StorageRecovery()
        XCTAssertTrue(normal.next(closedAtLaunch: false, storeOpen: true, sessionFailed: true, lockFailed: true) == (false, false))
    }

    /// #3701: a start the Keychain refused while the store was open (-25308 in a prewarmed launch, Sentry) restarts once
    /// when the app becomes active (an active app is unlocked), never while in the background, never twice.
    func testAStartRefusedWhileTheStoreWasOpenRestartsOnceWhenTheAppBecomesActive() {
        var r = StorageRecovery()
        XCTAssertTrue(r.next(closedAtLaunch: false, storeOpen: true, sessionFailed: true, lockFailed: true, active: false) == (false, false))
        XCTAssertTrue(r.next(closedAtLaunch: false, storeOpen: true, sessionFailed: true, lockFailed: true, active: true) == (true, true))
        XCTAssertTrue(r.next(closedAtLaunch: false, storeOpen: true, sessionFailed: true, lockFailed: true, active: true) == (false, false))
    }

    /// Review of #3706: a launch start's storage failure counts as the launch's whenever it arrives (also after the first
    /// activation); a storage failure after a start that went through (a later sign in) never does.
    func testOnlyTheFirstStartsAfterLaunchAreTheLaunchsOwn() {
        var late = LaunchStarts()
        late.note(sessionSettled: false, sessionStorageError: false, lockSettled: false, lockStorageError: false)
        late.note(sessionSettled: true, sessionStorageError: true, lockSettled: true, lockStorageError: true)
        XCTAssertTrue(late.sessionFailed)
        XCTAssertTrue(late.lockFailed)
        var later = LaunchStarts()
        later.note(sessionSettled: true, sessionStorageError: false, lockSettled: true, lockStorageError: false)
        later.note(sessionSettled: true, sessionStorageError: true, lockSettled: true, lockStorageError: true)
        XCTAssertFalse(later.sessionFailed, "a sign in that failed later is not the launch's")
        XCTAssertFalse(later.lockFailed)
    }

    /// The protected data notification runs the pending check itself; a launch already marked wipes nothing.
    func testThePendingCheckRunsOnceProtectedDataBecomesAvailable() throws {
        let store = KeychainSecureStore(service: serviceA)
        try store.putString(name: "left.over", value: "dummy-previous-install")
        let phone = try Phone(installed: -hour)
        phone.protectedData.value = false
        XCTAssertFalse(try phone.start(store))
        phone.protectedData.value = true
        XCTAssertTrue(try store.runPendingInstallCheck())
        XCTAssertFalse(try store.runPendingInstallCheck())
        XCTAssertEqual(try store.names(), [])
        try store.putString(name: "this.install", value: "dummy")
        // the next launch, locked again: the mark is read once available and nothing is wiped
        phone.protectedData.value = false
        XCTAssertFalse(try phone.start(store))
        phone.protectedData.value = true
        XCTAssertEqual(try store.names(), ["this.install"])
    }
}
