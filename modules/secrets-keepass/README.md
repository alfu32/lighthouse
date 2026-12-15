# secrets-keepass

Direct KeePass (KDBX 3.1 / 4.0 / 4.1) read/write and the `{{kp:...}}` secret provider (FR-ENV-08..10). Pure JVM, no natives.

```kotlin
val db = KeePassDatabase.open(Path.of("vault.kdbx"), password, keyFile, idleLockMillis = 300_000)
val providers = SecretProviders().register(KeePassSecretProvider(db))
val ctx = VariableContext(external = listOf(providers.asExternalSource()))
providers.interpolate(ctx, "Bearer {{kp:APIs/Stripe#api-token}}")   // secretsUsed lists the kp: names
providers.redactor(ctx)                                             // masks every issued value
```

References: `Group/Sub/Entry[#Field]`, `uuid:<uuid>[#Field]`; `\/` and `\#` escape names; root group name optional; default field `Password`.

Supported: ciphers AES-256, ChaCha20, Twofish; KDFs AES-KDF, Argon2d, Argon2id; gzip; key files (xml 1.0/2.0, 32 raw, 64 hex, any file).
Not supported: KDB 1.x, RC4 inner stream, Windows-account key, Argon2i, argon2 memory over 2 GiB.

Safety: protected values are held AES-GCM-sealed under a per-session key; `lock()`/idle lock zeroes keys and drops the model.
Save is temp + fsync + atomic rename, keeps `.bak`, verifies by re-decrypting, and refuses to overwrite a file changed on disk.
JVM limit: Strings from `Entry.field` cannot be zeroized; prefer `fieldChars`. `Interpolator` re-interpolates resolved values, so a secret containing `{{x}}` would be expanded.

Packaging: Bouncy Castle (bcprov) is a signed jar; exclude `META-INF/*.SF`, `*.DSA`, `*.RSA` when building the fat jar.

Verification status: not yet opened by KeePassXC/KeePass (not installed here). Tests cross-check against RFC 9106 Argon2 vectors and a JDK-only reference writer in `src/test` (`ReferenceKdbx`).
