# Session 4 — SSL Pinning

## Your task

Three pure functions in `dev.prep.pinning`:

- `SpkiPin.of(publicKey)` — compute the pin
- `PinSetPolicy.validate(pinSet, nowMs)` — the bricking guards
- `RotationPlanner.plan(targetSpki, fleet)` — may the server switch keys yet?

31 tests red. Sessions 1–3's 122 must stay green.

```bash
cd ~/StudioProjects/fintech-prep && ./gradlew :payments-core:test
```

## Why this is still pure JVM

`CertificatePinner` is an OkHttp class, not an Android one, and `PublicKey` /
`MessageDigest` are `java.security`. The genuinely Android-specific part of pinning is
about fifteen lines of XML, reproduced below — nothing worth an AGP dependency and a
40-second build for. The hard parts are all policy, and policy is testable in
milliseconds.

## The thing to hold onto

Pinning is the only control in this track that can take your app down **harder than the
attack it prevents**.

A wrong pin is not degraded service. Every TLS handshake fails, so every request fails —
including the remote-config fetch you were hoping would let you switch pinning off, and
including the call that would tell the user to update. There is no server-side rollback.
The only fix is an app release that users must voluntarily install while the app is
completely non-functional.

That asymmetry is why this session is mostly about *not* shipping a pin set, and why
`PinSetPolicy` returns every violation rather than the first.

## The three ideas

**1. Pin the SPKI, not the certificate.**
`PublicKey.getEncoded()` on an X.509 key already returns the DER SubjectPublicKeyInfo —
the exact bytes to hash. Pinning those means a certificate can be reissued with new
serial, dates, and signature, and the pin still matches. Pin the certificate bytes and
every routine 90-day renewal becomes an emergency release.

**2. A backup pin that is already deployed is not a backup.**
If both keys sit on the same load balancer, one breach takes the pair and leaves no key
your installed fleet already trusts. At least one backup must be held offline — generated,
pinned, never served. And they must expire on *different* dates: two pins with one deadline
is one pin.

**3. Rotation is an adoption problem, not a crypto problem.**
This is the one that gets teams. The order is always:

1. Ship a release pinning **both** the current and incoming keys.
2. Wait for adoption of that release to reach effectively everyone.
3. *Then* let the server start serving the new key.
4. Drop the old pin in a later release.

You cannot rotate faster than your slowest-updating user. Skip step 2 and the people who
have not updated cannot reach you at all — which means they cannot be told to update.

## The Android wiring, for reference

OkHttp, the runtime enforcement:

```kotlin
val pinner = CertificatePinner.Builder()
    .add("api.example.com", "sha256/AAAA…=")   // primary, serving now
    .add("api.example.com", "sha256/BBBB…=")   // backup, offline in the HSM
    .build()

OkHttpClient.Builder().certificatePinner(pinner).build()
```

Network Security Config, the declarative belt-and-braces (`res/xml/network_security_config.xml`):

```xml
<network-security-config>
    <domain-config>
        <domain includeSubdomains="true">api.example.com</domain>
        <pin-set expiration="2027-01-01">
            <pin digest="SHA-256">AAAA…=</pin>
            <pin digest="SHA-256">BBBB…=</pin>
        </pin-set>
    </domain-config>
</network-security-config>
```

Two details worth knowing about the XML form: `expiration` makes pinning **fail open**
after that date — deliberate, so a forgotten pin set degrades to normal validation instead
of bricking the app. And NSC pinning does not apply to user-installed CAs on debug builds
if you also declare a `debug-overrides` block, which is how you keep Charles working
without weakening release.

## Verify against production

```bash
openssl s_client -servername api.example.com -connect api.example.com:443 \
  | openssl x509 -pubkey -noout \
  | openssl pkey -pubin -outform der \
  | openssl dgst -sha256 -binary \
  | openssl enc -base64
```

`SpkiPin.of` must produce exactly this, prefixed with `sha256/`.

## When you're green

Escalation, as usual:

- What does pinning actually protect against, and what does it not? Be specific about
  Frida and a rooted device.
- Your PSP is behind a CDN that rotates leaf certificates weekly and will not tell you the
  key schedule. Now what?
- `RotationPlanner` says safe at 0.0005 bricked share. You have 40 million installs. Defend
  that call to a VP.
- The pin set is compiled into the APK. An attacker can read it, and can patch it out.
  Given that, why bother?

There is a model deficiency in this session, and it concerns the single most common
pinning mistake in production. Fourth time asking — find it before you implement around it.
