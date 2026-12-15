package lh.app.session

import lh.model.LhYaml
import lh.model.SessionSpec
import lh.session.ScriptedPeer

/** A small mail server written in the session language itself (server role), for designer tests and screenshots. */
object SessionFixtures {
    private val MAIL_SERVER = """
        framing: 'delimiter:\r\n'
        states:
          - name: greet
            steps:
              - {op: send, payload: '220 demo.example ESMTP ready\r\n', goto: command}
          - name: command
            maxVisits: 50
            steps:
              - {op: expect, closeOk: true}
              - op: branch
                cases:
                  - {when: '${'$'}{last} startsWith EHLO', goto: ehlo}
                  - {when: '${'$'}{last} startsWith "AUTH PLAIN AGFsaWNlAHMzY3JldA=="', goto: auth-ok}
                  - {when: '${'$'}{last} startsWith AUTH', goto: auth-bad}
                  - {when: '${'$'}{last} startsWith MAIL || ${'$'}{last} startsWith RCPT', goto: ok}
                  - {when: '${'$'}{last} == DATA', goto: data}
                  - {when: '${'$'}{last} == QUIT', goto: quit}
                otherwise: done
          - name: ehlo
            maxVisits: 50
            steps:
              - {op: send, payload: '250-demo.example\r\n250-SIZE 1000000\r\n250 AUTH PLAIN LOGIN\r\n', goto: command}
          - name: auth-ok
            steps:
              - {op: send, payload: '235 2.7.0 authenticated\r\n', goto: command}
          - name: auth-bad
            steps:
              - {op: send, payload: '535 5.7.8 bad credentials\r\n', goto: command}
          - name: ok
            maxVisits: 50
            steps:
              - {op: send, payload: '250 2.1.0 ok\r\n', goto: command}
          - name: data
            steps:
              - {op: send, payload: '354 end with <CRLF>.<CRLF>\r\n'}
              - {op: expect, framing: 'delimiter:\r\n.\r\n'}
              - {op: send, payload: '250 2.0.0 queued as 4F2A91\r\n', goto: command}
          - name: quit
            steps:
              - {op: send, payload: '221 bye\r\n'}
          - name: done
            steps: []
    """.trimIndent()

    /** user alice / password s3cret. */
    fun mailServer(): ScriptedPeer = ScriptedPeer(LhYaml.decode(SessionSpec.serializer(), MAIL_SERVER))

    /** A hand-written client for the same server: greeting, EHLO with capability capture, AUTH PLAIN, QUIT. */
    val LOGIN_CLIENT = """
        framing: 'delimiter:\r\n'
        export: [mail.banner]
        states:
          - name: greeting
            steps:
              - {op: expect, name: banner, regex: '^220 (\S+)', captures: [{var: mail.banner, group: "1"}]}
              - {op: send, name: hello, payload: 'EHLO {{stage}}.example\r\n'}
              - {op: expect, name: capabilities, regex: '^250 ', skip: '^250-', collect: caps}
              - op: branch
                cases:
                  - {when: '${'$'}{caps} contains PLAIN', goto: login}
                otherwise: unsupported
          - name: login
            steps:
              - {op: send, name: credentials, encoding: template, sensitive: true, payload: 'AUTH PLAIN @{base64("\0{{user}}\0{{password}}")}\r\n'}
              - {op: expect, name: accepted, regex: '^235 ', otherwise: rejected}
              - {op: assert, name: server offers LOGIN too, when: '${'$'}{caps} contains LOGIN'}
              - {op: send, payload: 'QUIT\r\n'}
              - {op: expect, regex: '^221', closeOk: true}
          - name: rejected
            steps:
              - {op: fail, message: 'login rejected: ${'$'}{last}'}
          - name: unsupported
            steps:
              - {op: fail, message: 'no AUTH PLAIN'}
    """.trimIndent()

    fun loginClient(): SessionSpec = LhYaml.decode(SessionSpec.serializer(), LOGIN_CLIENT)
}
