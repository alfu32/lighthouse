# Negotiation sessions

A negotiation session is a scripted conversation over TCP, TLS or UDP: send some bytes, wait for a reply, pick a value out of
it, decide what to do next. Use it for protocols that need more than one request/response, such as SMTP with STARTTLS and
login, a binary handshake with a checksum, or a Redis `AUTH` + `SET` + `GET`. The request has `protocol: session`.

Two ways to use it:

- **A library protocol.** `session: {library: smtp, with: {...}}` runs a bundled definition. `lh net protocols` lists them.
- **Your own definition.** Write `states:` and `steps:` yourself (see the binary example below). You can also start from a
  library protocol and replace or add states.

```
lh net protocols                          # the bundled protocols and their status
lh net show smtp                          # coverage, parameters, exported variables, states
lh net new smtp -o api/mail.req.yaml      # a ready request (add --inline to copy the whole definition and edit it)
lh run . --trust                          # session scripts need --trust like any other script
```

## A library protocol

```yaml
format: 1
name: Mail send
protocol: session
session:
  library: smtp
  host: mail.example.test
  port: "587"
  with:
    starttls: required
    username: alice
    password: "{{smtpPass}}"        # a secret variable stays masked in every report
    from: lh@example.test
    to: ops@example.test
    subject: Deploy
    body: All good.
  export: [smtp.authenticated]       # copied to the run, so later requests can use {{smtp.authenticated}}
assertions:
  - type: bodycontains
    value: queued as
```

The response body is a JSON object with the final `state`, the `variables` the session set, and the transcript. The
transcript frames appear as `messagesIn` / `messagesOut` in reports. Variables listed in `export` are visible to later
requests as `{{name}}`. Each `assert` step shows up as a test case.

## Model reference

Two kinds of variables meet in a session. `{{name}}` is a collection/environment variable and is replaced by the runner before
the session starts. `${name}` is a session variable (a parameter, `set`, a capture) and is replaced at each step.
`${name|filter}` applies one of `hex`, `unhex`, `base64`, `unbase64`, `len`, `upper`, `lower`, `trim`, `urlencode`, `json`.

| Field | Meaning |
|---|---|
| `library`, `with` | Bundled protocol and its parameters. |
| `transport` | `tcp` (default), `tls` (TLS from the first byte) or `udp`. |
| `host`, `port`, `tls` | Target and the usual TLS trust settings (see [tls.md](tls.md)). |
| `framing` | How received bytes become frames: `none`, `line`, `delimiter:..`, `fixed:n`, `length:off,size,be\|le,adjust`, `tlv:..`, `stxetx`, `all`, `ber`. A state may override it. |
| `connectTimeoutMs`, `timeoutMs`, `stepTimeoutMs` | Defaults 10 s, 30 s (whole session), 5 s (one `expect`). |
| `params`, `vars` | Typed parameters (`string`, `int`, `bool`, `secret`, `enum`) and initial variables. |
| `states` | Named lists of `steps`. The session starts in `start` (default: the first state) and ends successfully when a state runs out of steps. `maxVisits` guards loops. |
| `export` | Variables copied to the run when the session succeeds. |

Steps (`op`):

| op | What it does |
|---|---|
| `send` | Send `payload` as `text` (escapes allowed), `hex`, `base64` or `template`. `sensitive: true` hides the bytes from the transcript. |
| `expect` | Read frames until one matches `regex`, `contains`, `equals`, `startsWith` or `hex` (`??` = any byte, at `offset`). `skip` ignores frames; `otherwise` and `onTimeout` jump to a state; `retransmit` resends for UDP; `captures` extract variables. |
| `match` | The same matching and captures, applied to a variable instead of a frame. |
| `branch` | The first of `cases` whose `when` holds picks the next state (`else` or no `when` always holds). |
| `goto` | Jump to a state. Any step may carry `goto` to jump after it succeeded. |
| `set`, `compute`, `incr` | Assign, evaluate a payload template into a variable, add to a number. |
| `assert` | `when` must hold. Reported as a test; `required: true` fails the session. |
| `upgrade-tls`, `tls-info` | STARTTLS on the open connection; copy the handshake details into `tls.*` variables. |
| `open`, `close`, `shutdown-output` | Secondary connections (FTP data channel), closing, half close. |
| `wait`, `log`, `fail`, `end` | Pause, note, fail with a message, stop successfully. |

Conditions: `${code} == 250`, `${caps} contains STARTTLS`, `${n} < 3`, `${x} matches ^2`, `defined name`, `not ...`, `a && b`,
`a || b`. Integer expressions support `+ - * /`.

Captures (`captures:` on `expect`/`match`) take one source: `group` or `regex` (text), `offset` + `length` (bytes), or `tlvTag`.
`as` converts: `text`, `hex`, `base64`, `uint`, `uint-le`, `int`, `hexint`, `ipv4`, `ipv6`, `cstring`, `len`, `dns`.

Payload templates (`encoding: template`) build binary messages. `@[name]...@[/name]` marks a region, `$next`, `$prev` and
`$name` refer to bytes after, before or inside it, and `@{...}` calls functions: `len`, `u8`..`u64` (`le` suffix), `varint`,
`crc16`, `crc16ccitt`, `crc16xmodem`, `crc32`, `adler32`, `xor`, `lrc`, `md5`, `sha1`..`sha512`, `hmac`, `hex`, `base64`,
`unhex`, `unbase64`, `h("..")`, `concat`, `repeat`, `str`. A length that covers a checksum that covers a header just works.

Failures say where they happened: the state, the step, and what was received instead.

## A custom binary protocol with a checksum

A 2-byte length prefix, a type byte, a payload and a CRC-16. The reply is checked and its token is exported to later requests.

```yaml
format: 1
name: Token login
protocol: session
session:
  host: 127.0.0.1
  port: "9000"
  framing: "length:0,2,be,0"
  export: [token]
  states:
    - name: login
      steps:
        - op: send
          encoding: template
          payload: '@{u16(len($m))}@[m]@[c]\x01{{device}}@[/c]@{u16(crc16($c))}@[/m]'
        - op: expect
          hex: "?? ?? 81"
          captures:
            - {var: token, offset: "3", length: "4", as: hex}
            - {var: content, offset: "2", length: "5"}
            - {var: crc, offset: "7", length: "2", as: uint}
        - {op: compute, var: expected, as: text, value: '@{str(crc16(unhex("${content}")))}'}
        - {op: assert, name: reply CRC is valid, when: '${crc} == ${expected}', required: true}
```

A later request can send `{{token}}`. `modules/net-session/src/main/resources/protocols/iso8583.yaml` is a second worked example.

## Variables a library protocol sets

`lh net show <id>` prints them. A few: `smtp.authenticated`, `smtp.queued`, `dns.answer`, `dns.rcode`, `ntp.unixTime`,
`tls.version`, `tls.cipher`, `tls.peer.subject`, `modbus.registers`, `pg.serverVersion`. Names of protocols that define
credentials use `type: secret` parameters; those never appear in the transcript, the variables or any report.

## The library

Status: **full** means the usual conversation works and is covered by a test against an in-process fake server bound to
127.0.0.1; **handshake** means only the connection setup is implemented; **example** is a pattern to copy. Each row says what is
not covered.

| Id | Protocol | Status | Not covered |
|---|---|---|---|
| `smtp` | SMTP/ESMTP | full | CRAM-MD5, XOAUTH2, SMTPUTF8, dot-stuffing, several recipients (EHLO, STARTTLS, AUTH PLAIN/LOGIN, MAIL/RCPT/DATA, QUIT work) |
| `pop3` | POP3 | full | APOP, SASL |
| `imap` | IMAP | full | AUTHENTICATE/SASL; LOGIN, STARTTLS, SELECT, FETCH work |
| `ftp` | FTP | full | FTPS (AUTH TLS), transfers (RETR/STOR); passive LIST only |
| `http` | Raw HTTP/1.1 | full | gzip, pipelining, interim 1xx; one request per connection |
| `http-connect` | HTTP CONNECT proxy | full | Digest/NTLM proxy auth |
| `socks5` | SOCKS5 | full | BIND, UDP ASSOCIATE, GSSAPI |
| `proxy-protocol` | PROXY protocol v1 and v2 | full | TCP6, UNIX, UDP families, v2 TLVs, LOCAL |
| `tls-probe` | TLS handshake inspection | handshake | Cipher/version enumeration, OCSP stapling, resumption |
| `dns` | DNS over UDP and TCP | full | EDNS0, DNSSEC, DoT, automatic TCP retry on truncation, zone transfer |
| `ntp` | NTP client | full | Offset/delay calculation, authentication |
| `syslog` | Syslog UDP/TCP | full | Structured data, TLS specifics |
| `telnet` | Telnet option negotiation | handshake | Refuses every option; no NAWS/TTYPE replies, no login dialogue |
| `redis` | Redis RESP2 | full | RESP3, pipelining, pub/sub |
| `memcached` | Memcached text | full | Binary and meta protocols, SASL |
| `mqtt` | MQTT 3.1.1 CONNECT probe | handshake | Publish/subscribe (use the `mqtt` protocol), MQTT 5 |
| `stomp` | STOMP 1.2 | full | Transactions, heart-beating |
| `postgres` | PostgreSQL | full | Extended query protocol, GSS/SSPI, COPY, SCRAM channel binding |
| `mysql` | MySQL greeting | handshake | No login |
| `ldap` | LDAP simple bind | full | SASL binds, search |
| `modbus` | Modbus/TCP | full | Only function 3 (read holding registers) |
| `websocket` | WebSocket opening handshake | handshake | Data messages (use the `websocket` protocol) |
| `iso8583` | Custom length-prefixed binary example | example | Primary bitmap and three fields only |

Not in the library: SSH (banner and KEXINIT inspection), CRAM-MD5/SCRAM for mail, NTLM, record-to-session capture, server-role
mock sessions beyond the in-process test peer, fault injection and a state-graph view.

## The desktop designer

A request with `protocol: session` opens the designer instead of the plain editor. It has a state and step table, a YAML mode
that edits the same definition (switching keeps both in sync), a library picker that fills in a protocol's parameters, and a
Run button. A run shows the live transcript (sent and received bytes with the state and step that produced them), the
captured variables and the `assert` results; steps can be paused and stepped through. Secret parameters are masked.
