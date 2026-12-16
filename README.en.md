# HypixelTranslate-Proxy

**A local proxy for Minecraft Java 1.8.9 (protocol 47) — chat translation in both directions, plus stats in the Tab list.**

[中文文档](README.md)

![Java](https://img.shields.io/badge/Java-17%2B-007396?logo=openjdk&logoColor=white)
![Minecraft](https://img.shields.io/badge/Minecraft-1.8.9%20(protocol%2047)-62B47A)
![License](https://img.shields.io/badge/License-MIT-blue)

The proxy **terminates** your client connection locally (so the client side is plaintext), then logs in to the upstream server for real with your own Microsoft account. That is why chat can be read, translated and rewritten.

```
client ──▶ proxy 127.0.0.1:25565 ──▶ upstream (accelerator IP / mc.hypixel.net) ──▶ server
            ↑ plaintext, readable          ↑ encrypted, proxy's own session
```

Chat reading, translation and display-name rewriting only. No packet automation, no auto-walking, no farming.

## Why not just an accelerator IP?

|  | Accelerator IP | This proxy |
|---|---|---|
| Path | L4 tunnel: rewrites the handshake hostname, forwards ciphertext | Terminates the client connection, then logs in separately |
| Can read chat | No | Yes — plaintext exists on your machine |
| Cost | None | One account = one session; needs Java locally |
| Purpose | Better routing only | Translation / packet rewriting / stats |

## Features

- **Incoming chat**: server messages are translated to `translate.targetLanguage` (code default `zh-CN`, changeable); the translation is appended as its own line (`└ …`), queued by sequence so lines never interleave.
- **Outgoing chat**: your text is translated to `outgoingTargetLanguage` (default `en`) before sending; for chat commands (`/pc`, `/msg`, …) only the body is translated, the command and player name are kept.
- **Token friendly**: slang (`gg`, `lol`, `ez`…), very short lines, repeated spam, `[NPC]` dialogue and non-player messages are skipped. With `targetLanguage` set to English, pure-English lines are skipped too — only lines containing Chinese/Japanese/Russian or accented letters go to the model.
- **Reasoning off by default**: requests use the provider's lowest/no-thinking setting — `thinking=disabled` on DeepSeek, `reasoning.enabled=false` on OpenRouter, and the lowest `reasoning_effort` on OpenAI/Groq; any other OpenAI-compatible endpoint first tries `reasoning_effort=none`. If a model forbids it (mandatory reasoning or unknown parameter), the parameter is dropped and the request retried instead of failing.
- **Tab FKDR**: FKDR and friends appended to each name; nameplates untouched. Data from the official Hypixel API, a third-party stats site, or `auto` fallback.
- **Cheat detection**: when the third-party source returns an Urchin flag, a single local chat line tells you who it is (once per player per round — reset when the round changes, visible only to you). Requires `tab.enabled = true`; the settings live under `tab.cheatWarn`.
- **Custom MOTD** for the multiplayer list.
- **Lifecycle binding**: client disconnect kills the upstream session, and vice versa.

### In-game command

`/htp` is handled locally by the proxy and **never sent to the server**, so it does not collide with Hypixel commands.

One command per feature: `/htp <feature> on|off`. `on` enables, `off` disables.

| Feature | Effect |
|---|---|
| `translate` | Master translation switch (incoming + outgoing) |
| `outgoing` | Outgoing translation; requires `translate` to be on |
| `tab` | Tab FKDR |
| `cheat` | Cheat detections; requires `tab` to be on |
| `/htp status` | Show the current state of all four switches |

Type `/htp ` and press Tab to complete feature names; press Tab again to complete `on/off`. The switches change the running config in memory and are not written back to `config.json`.

## Supported languages

- **Config templates**: Windows with a Chinese UI language (Simplified or Traditional) uses the Chinese config; any other Windows language uses the English config (`config.en.json`); macOS / Linux always uses the Chinese config.
- **Chat translation**: the target language depends on the translation model. Common values are `zh-CN`, `en`, `ja`, `ko`, `ru`, `es`, `fr`, and `de`; use any language code the model supports.
- **Pure-English skip**: when `targetLanguage` is English (`en` / `en-US` / …), pure-English chat is not sent to the model; lines with Chinese, Japanese, Russian, or accented letters are still translated.

## Quick start

Requires **Java 17+**.

```bash
java -jar HypixelTranslate-Proxy.jar
```

Build from source:

```bash
mvn -DskipTests package
java -jar target/HypixelTranslate-Proxy.jar
```

The build produces a shaded, runnable fat jar.

First run generates `config.json`, prints a Microsoft device code (open <https://www.microsoft.com/link>), and stores the token in `auth.json`. Then set at least `translate.apiKey`, and `tab.hypixelApiKey` if you want Tab FKDR.

The first-run template follows the **Windows UI language**:

- Windows with a Chinese language (Simplified or Traditional, `zh…`) → Chinese config
- Any other Windows language → English config
- macOS / Linux → Chinese config, unchanged

An existing `config.json` is never overwritten. Back it up or delete it if you want to regenerate with the other language.

In game: Multiplayer → Direct Connect → `127.0.0.1:25565`.

### Behind an accelerator IP

```json
{
  "upstreamHost": "1.2.3.4",
  "upstreamPort": 25565
}
```

Keep the handshake hostname at its default `mc.hypixel.net` — Hypixel routes by that hostname, not by the IP you dialed.

## Custom cape (OptiFine / Badlion)

Only your own OptiFine cape is replaced; other players' OptiFine capes still load from the official server.

1. Put a 64x32 PNG named `YourMinecraftName.png` in `capes\` next to the jar (e.g. `capes\Steve.png`).
2. As administrator, add these two lines to `C:\Windows\System32\drivers\etc\hosts`:

   ```
   127.0.0.1 s.optifine.net
   127.0.0.1 forward-of.badlion.net
   ```

3. Right-click `Start.bat` and choose "Run as administrator" (it stops IIS / W3SVC to free port 80, then starts the proxy). Keep `cape.enabled` as `true` in `config.json`.
4. Fully exit and restart Minecraft before joining a server.

Notes: a vanilla OptiFine 1.8.9 launcher only needs the first hosts line. Badlion uses `https://forward-of.badlion.net`; the jar embeds a local certificate and on first start creates `badlion-truststore.jks` and sets the user environment variable `JAVA_TOOL_OPTIONS`, so restart the Badlion launcher once after the first start. To disable the feature, set `cape.enabled` to `false` and remove the hosts lines.

## How it works

**Client side** — the proxy deliberately never sends `EncryptionRequest`, so client → proxy traffic stays plaintext.

**Upstream login** — the full 1.8.9 flow: handshake, `LoginStart`, RSA-encrypted shared secret and verify token, `sha1(serverId + secret + publicKey)` posted to the sessionserver (on a separate pool, never on the Netty event loop), `EncryptionResponse`, AES/CFB8 (key = IV = shared secret) applied before framing, `SetCompression` with zlib, then `LoginSuccess`.

**Chat** — clientbound `0x02` JSON components are flattened (`{"translate":"chat.type.text"}` → `Steve: text`), filtered and sent to `{baseUrl}/chat/completions`. The outbox re-emits the original packet followed by a `└ translation` line at the `CHAT` position (the `SYSTEM` position is a fixed-line channel in 1.8 and would overwrite itself). Serverbound `0x01` is only translated when it contains CJK, is under 100 characters, does not start with `!`, and `apiKey` is set; chat commands keep their command and player name. On timeout, failure or a full queue the original message is sent anyway.

**Tab** — 1.8's `0x38` has a `displayName` field used only by the Tab list (nameplates use the real name), so appending stats is a single `action=3` update. Since a non-empty `displayName` makes the client stop applying scoreboard teams, the proxy mirrors `0x3E` team packets (prefix/suffix/colour) for names whose `displayName` is empty. When the server does provide a `displayName`, it is kept byte-for-byte and stats are appended after it, so its red/green colour and team prefix are preserved; only an empty `displayName` is rebuilt as the plain player name with the team colour; when there is no team colour, no `color` is written at all, so the client keeps its own default colour instead of being forced to white. No team prefix/suffix is added; `showRankPrefix` still prepends the rank tag (e.g. `[MVP+]`) without changing the name colour. The 1.8 `0x3E` parser reads `collision rule` before the colour byte, so team colours are not lost to a shifted packet layout.

## Privacy and safety

- Chat content is sent to whatever `translate.baseUrl` points at.
- Player names are POSTed to `thirdPartyBaseUrl` when the stats source is `auto` or `thirdparty`.
- `auth.json` holds a **plaintext** refresh token. Never commit or share it.
- `listenHost` defaults to `127.0.0.1`. Setting `0.0.0.0` lets anyone on your network use your account.
- No chat is written to disk; only the console shows translation results.

## Known limitations

1. One instance = one account = one session.
2. 1.8.9 only (protocol 47), no version translation.
3. If team packets arrive after the player-list packet, the first Tab frame may briefly lack the team prefix/colour; the proxy refreshes within about 500 ms, so a white frame can still flash very briefly.
4. Limited translation throughput: 4 workers plus a per-message timeout; heavy spam drops translations.
5. Shared exit IP with public accelerator IPs may affect the server's risk scoring.
6. Tab FKDR cache lives only for the current session; a reconnect queries again.
7. A local LLM endpoint without an API key only works for incoming chat — outgoing CJK text is not intercepted when `apiKey` is empty (any non-empty placeholder works).
8. Core paths have been tested on real Hypixel: Microsoft login/sessionserver, accelerator routing, displayName rendering with the real Tab structure, Tab FKDR, chat translation, and Urchin cheat detections. Long-run stability is not covered by this test.
9. Urchin cheat flags' hit rate and false positives depend on the third-party database; they are shown exactly as the API returns them. `confirmed_cheater` is not an official ban record — treat it as a hint only.

## Cheat detection (`tab.cheatWarn`)

A part of the Tab module: it only works when `tab.enabled = true`. Tab off means no lookup, no warning.

Only the third-party stats site returns the Urchin pair (`urchin_blacklist_status` / `urchin_type` / `urchin_reason`), so it can only fire in these cases:

- `dataSource = "thirdparty"` — every lookup goes to the third-party site; any flag is shown.
- `dataSource = "auto"` — only for lookups the official API could not answer (no key, 429 cooldown, not found, 300/day quota used up). **While the official quota is still available and the official API answers, that data carries no Urchin fields, so nothing is shown.**
- `dataSource = "official"` — never shown: the official `/player` endpoint has no Urchin fields.
- In `auto`, once the official quota is gone, players previously cached from the official API get one extra third-party lookup just for the Urchin flag — the cache does not suppress warnings.

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | switch inside Tab; nothing happens when `tab.enabled = false` |
| `minLevel` | `any` | `any` = warn on any flag; `confirmed` = only `confirmed_cheater` |
| `maxPerSession` | `20` | cap per round, to avoid flooding on big servers |

Line format (written straight into your own chat, never sent to the server):

```
[Urchin] Steve [作弊确认] confirmed_cheater · legitscaff · Blacklisted
```

`confirmed_cheater` → `[作弊确认]`, other types → `[疑似作弊]`, blacklist only → `[有标记]`. Once per player per round; the dedupe set and the counter reset when the round changes (player list turns over and fewer than a quarter of the names are known). The line is injected locally at the `CHAT` position, bypassing the translation pipeline, so it is never translated.

Flags come from the community Urchin database, not an official ban record. The warning has been **tested in real Hypixel matches and works**; hit rate and false positives depend on the third-party database, and `confirmed_cheater` is not an official ban.

## Disclaimer

Not affiliated with Mojang, Microsoft or Hypixel. For studying the Minecraft protocol and personal use only. Using an unofficial client/proxy may violate a server's terms and get your account banned — use at your own risk. The login flow uses Microsoft's device-code flow as an unofficial client and may stop working at any time.

## Contact

- Email: 3844005667@qq.com
- Issues and PRs are also welcome in the repo

## License


[MIT](LICENSE).
