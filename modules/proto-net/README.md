# proto-net — raw TCP / TLS / UDP (FR-NET, 03 §5.3.1 layers 1–2)

`lh.net.NetEngine` (protocol id `net`, ServiceLoader-registered) executes `Request.net` (`NetSpec`).
The negotiation session interpreter (multistep, STARTTLS scripts, `*.codec.yaml`) is R3 and builds on the pieces below.

## Pieces

| Piece | Class |
|---|---|
| Transport | `Connection` (TCP, TLS, UDP unicast/broadcast/multicast), `Connections.open(spec)`, in-place `upgradeTls` (STARTTLS) |
| Framing | `Framer`: `NoneFramer`, `DelimiterFramer`, `FixedFramer`, `LengthFieldFramer`, `TlvFramer`, `StxEtxFramer`; `Framers.from(spec)` |
| Termination | `TerminationRule`: idle, close, bytes, delimiter, regex, frames, length-prefix |
| Exchange | `Exchange.run(spec, sink)`: connect, send, receive, frame (blocking) |
| Transcript | `Transcript`: direction, time, raw bytes; `render()` gives a hexdump |
| Templates | `PayloadTemplate.render`, `Functions`, `Checksums`, `Pack`, `ByteCodec`, `Escapes`, `Hexdump` |
| Assertions | `ByteAssertions` (equals, contains, regex, length, frame-count, no-data-within) |

## Event mapping (`ExecEvent`)

1. `Started(name)`
2. `Message(OUT, payload)` + `Sent(bytes)` when a payload is sent
3. `Message(IN, frame)` per framer frame (a trailing incomplete frame is delivered too, after a `warn` Log)
4. `Log("debug", transcript hexdump)`
5. `Response(HttpResponse)`: summary
   - `status` 200 `OK` when the rule was met (idle and close also count when they end the exchange normally), 408 `Timeout` when it was not met within `timeoutMs`, 499 `Closed`/`Cancelled` when the peer closed first or the run was cancelled
   - `statusText` = `<text> (<terminated-by>)`; `body` = all received bytes
   - headers `x-net-transport`, `x-net-remote`, `x-net-terminated-by`, `x-net-frames`, `x-net-bytes-in`, `x-net-bytes-out`
   - timings: dns, connect, tls, `ttfbMs` = send to first byte, total
6. `TestResult` per assertion
7. `Completed`, or `Failed` (without `Completed`) for validation, connect, TLS, IO and framing errors

## Notes

- UDP: each datagram is one frame; the configured framer is ignored; empty datagrams are skipped. Unicast sockets are connected (source filtering, ICMP port-unreachable becomes a failure). To receive multicast traffic the socket binds `localPort`, defaulting to the group port.
- SNI is never sent for IP literals. With `verify: true` the host name / IP SAN is checked.
- `payloadEncoding: text` is a literal; use `template` for escapes (`\r\n`, `\xHH`) and `@{...}` functions.
- Template segments evaluate lazily, so a length may cover a checksum that covers a region.
- Shorthand arguments (`delimiter:`, `regex:`) are not trimmed.
