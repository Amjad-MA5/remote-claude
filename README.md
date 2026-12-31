# Tether

Follow and prompt the Claude Code sessions on your computer from an Android phone.

- **`bridge/`** runs on the computer. It reads your sessions and runs Claude Code through the [Claude Agent SDK](https://code.claude.com/docs/en/agent-sdk). Tether has no login of its own and never asks for yours: Claude Code signs in as it always does on that computer.
- **`android/`** is the phone app. It talks only to your bridge.

In the app you can:

- see every session, grouped by what needs you, what is working and what is done
- read a session live and send it prompts, also while it is working
- approve or refuse actions, answer questions, review plans, stop a turn, change the permission mode
- start a new session in any project you have used
- get a notification when a session needs you or finishes

## Set up

You need Node 22.18 or later and [Claude Code](https://code.claude.com/docs/en/overview), signed in with your own account or API key, on the computer. The phone needs Android 8 or later.

**1. Start the bridge.** On the computer, open the [project page](https://github.com/Amjad-MA5/remote-claude), click **Code → Download ZIP** and unzip it somewhere it can stay. Or use Git: `git clone https://github.com/Amjad-MA5/remote-claude.git`.

On Windows, double-click `bridge/start.cmd` in that folder. Elsewhere, run this in it:

```sh
cd bridge
npm install
npm start
```

It prints a QR code. If the firewall asks, allow Node on the network you use.

**2. Install the app.** On the phone, download the APK from the [releases page](../../releases) and open it. Android asks you to allow installs from your browser first.

To build it yourself instead, turn on USB debugging, connect the phone and run `./gradlew installDebug` in `android/`. That needs JDK 17 or later and the Android SDK (set `sdk.dir` in `android/local.properties`, or open `android/` in Android Studio). An app you built can't update one from the releases page, or the other way round; uninstall the old one first.

**3. Pair.** Scan the QR code in the app, or paste the `tether://` link printed below it. Phone and computer must be on the same network at this point.

The bridge has to be running, and the computer awake, whenever you want to use the app.

**4. Keep it running (optional, Windows).** Double-click `bridge/autostart-on.cmd` to run the bridge without a window whenever you are signed in to Windows. If it stops, it is started again in about two minutes. Its messages go to `~/.tether/bridge.log`. Double-click `bridge/autostart-off.cmd` to stop it and turn this off.

## Away from home

Install [Tailscale](https://tailscale.com) on the computer and the phone and sign in to the same account on both. Then restart the bridge while the phone is still on your home network. The app picks up the computer's Tailscale address when it reconnects, without pairing again, and from then on uses whichever address answers.

Don't forward the port on your router. That would leave only the token between the internet and your computer.

## Sessions that are open on the computer

Two programs writing to one session can lose messages, so the bridge doesn't do that silently. If you prompt a session that is open in a terminal or VS Code, the app asks:

- **Continue in a copy** starts a new session with the same history.
- **Continue here** adds to the same session. Reopen it on the computer before you type there again. Not offered while the session is working.

Approvals for a session that runs in a terminal or VS Code have to be answered there. The app tells you that it is waiting.

## Commands

Run these in `bridge/`:

| Command | What it does |
| --- | --- |
| `npm start` | Runs the bridge |
| `npm run pair` | Shows the pairing code again, also while the bridge is running |
| `npm run reset` | Makes a new code. Paired phones stop working. Stop the bridge first |
| `npm start -- --port 8766` | Uses another port. Pair again afterwards |
| `npm run pair -- --host my-pc.example` | Adds an address to the code |
| `npm test` | Runs the tests. For the app: `./gradlew testDebugUnitTest` in `android/` |

## Security

**A paired phone can run commands on your computer.** Treat the pairing code like a password, and run `npm run reset` if you lose the phone.

- Traffic is encrypted. The app accepts only the certificate whose fingerprint is in the pairing code.
- The bridge listens on every network the computer is on, public Wi-Fi included. Every request needs the token from the pairing code. The token is stored in `~/.tether/config.json` on the computer and in the app's private storage on the phone, where it is left out of backups.
- The app can't turn on the mode that skips all permission checks. "Always allow" shows exactly what it allows and for how long, and is left out when that is too long to show.
- Notifications hide their content on the lock screen if the phone is set to do so.

## Limits

- It covers sessions on the computer that runs the bridge, not cloud sessions from claude.ai/code. As of December 2026 there is no documented API that would let another app reach those.
- Notifications need a connection between phone and computer; there is no push service. The app keeps one open in the background, which is why Android shows "Listening to …". If the phone was offline, it catches up when it reconnects. Some phones stop background apps anyway; if alerts are late, turn off battery optimisation for Tether.
- Prompts are text only.
- Sessions started from the phone use your normal Claude plan and limits.

## The official alternative

Claude Code has its own [Remote Control](https://code.claude.com/docs/en/remote-control): run `/remote-control` in a session and continue it in the Claude app. It drives the same live session as the terminal, needs no bridge or Tailscale, and the Claude app also shows cloud sessions. Tether is for going through older sessions without preparing them first, and for keeping the connection between your own devices.

Tether is not made or endorsed by Anthropic. It is meant for one person using their own account on their own computer. Don't run it as a service for others: Anthropic [doesn't allow](https://code.claude.com/docs/en/legal-and-compliance) third parties to offer claude.ai login or to pass other people's requests through a Claude plan.

## Licence

[MIT](LICENSE). The app also contains IBM Plex ([SIL Open Font License](android/licenses/IBM-Plex-OFL.txt)), AndroidX, Kotlin, OkHttp and ZXing ([Apache 2.0](android/licenses/Apache-2.0.txt)), and the [Public Suffix List](https://publicsuffix.org) that comes with OkHttp (MPL 2.0). The Claude Agent SDK, which the bridge installs from npm, is under Anthropic's own terms.
