# Telegram TDLib database-key storage

```kotlin
val databaseKeyProvider = AndroidKeystoreTelegramDatabaseKeyProvider(context)
val client = TdLibTelegramPersonalAccountClient(context, databaseKeyProvider)
```

- Each Telegram account UUID receives a separate random 256-bit TDLib database key.
- The wrapping AES-256 key is generated inside Android Keystore and is non-exportable.
- The TDLib key is stored only as AES-GCM authenticated ciphertext in app-private storage.
- The account UUID is authenticated as additional data, preventing a wrapped key record from being moved between accounts.
- Key records are written atomically. Missing/corrupt records or missing Keystore keys fail closed.
- If a TDLib database already exists but its wrapped-key record is missing, the provider refuses to create a replacement key.
- The provider returns a fresh byte array; the TDLib adapter is responsible for wiping it after use.

## Validation still required

CI unit tests validate UUID scoping and alias separation. Android Keystore behavior, persistence across process/device restart, account isolation, and TDLib database reopen must still be verified on a physical Android device before live Telegram login is enabled. Keystore-backed data may not survive uninstall or device credential/Keystore invalidation; users must be warned before clearing app data or uninstalling.
