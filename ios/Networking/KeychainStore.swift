//
//  KeychainStore.swift
//  TelemetryApp
//
//  Created by Alex on 14.01.26.
//

import Foundation
import Security

enum KeychainError: Error {
    case unhandled(OSStatus)
}

final class KeychainStore {
    static let shared = KeychainStore()

    private let service = "TelemetryApp"
    private let userDefaultsPrefix = "volatile.keychain."

    // Эти ключи не должны переживать uninstall, когда включён QA-флаг.
    private let volatileKeys: Set<String> = [
        "auth_bearer_token",
        "telemetry_device_id_v1"
    ]

    private init() {}

    // These are used by authorized background trip recording and delivery.
    private let backgroundKeys: Set<String> = [
        "telemetry_device_id_v1", "auth_bearer_token", "appattest_key_id", "local_monitor_driver_binding_v1"
    ]

    private func accessibility(for key: String) -> CFString {
        backgroundKeys.contains(key) ? kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly : kSecAttrAccessibleWhenUnlocked
    }

    func set(_ value: Data, for key: String) throws {
        if shouldUseUserDefaults(for: key) {
            UserDefaults.standard.set(value, forKey: userDefaultsKey(for: key))
            return
        }

        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key
        ]

        let attributes: [String: Any] = [
            kSecValueData as String: value,
            kSecAttrAccessible as String: accessibility(for: key)
        ]

        let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            var addQuery = query
            addQuery[kSecValueData as String] = value
            addQuery[kSecAttrAccessible as String] = accessibility(for: key)
            let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
            guard addStatus == errSecSuccess else { throw KeychainError.unhandled(addStatus) }
        } else if status != errSecSuccess {
            throw KeychainError.unhandled(status)
        }
    }

    func get(_ key: String) -> Data? {
        try? readExisting(key)
    }

    /// Missing and inaccessible are different states. Never create an identity
    /// merely because a protected item cannot be read.
    func readExisting(_ key: String) throws -> Data? {
        if shouldUseUserDefaults(for: key) {
            return UserDefaults.standard.data(forKey: userDefaultsKey(for: key))
        }

        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]

        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw KeychainError.unhandled(status) }
        return result as? Data
    }

    /// Update the accessibility attribute only; do not rewrite the secret.
    func prepareBackgroundAccess() {
        for key in backgroundKeys where !shouldUseUserDefaults(for: key) {
            let query: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: service,
                kSecAttrAccount as String: key
            ]
            let status = SecItemUpdate(query as CFDictionary,
                [kSecAttrAccessible as String: accessibility(for: key)] as CFDictionary)
            if status != errSecSuccess && status != errSecItemNotFound {
                FileLogger.shared.log("[KEYCHAIN] background migration deferred status=\(status)")
            }
        }
    }

    func delete(_ key: String) {
        if shouldUseUserDefaults(for: key) {
            UserDefaults.standard.removeObject(forKey: userDefaultsKey(for: key))
        }

        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key
        ]
        SecItemDelete(query as CFDictionary)
    }

    private func shouldUseUserDefaults(for key: String) -> Bool {
        FeatureFlags.uninstallSafeLocalPersistence && volatileKeys.contains(key)
    }

    private func userDefaultsKey(for key: String) -> String {
        userDefaultsPrefix + key
    }
}
