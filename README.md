# Discord Capture

An Android app that reads Discord messages off your screen while you scroll and saves them as a plain-text file.

It uses Android's accessibility service, the same system screen readers use. It doesn't need a Discord token, a bot or the Discord API, and it has no internet permission. It only reads the Discord app, and files go to `Downloads/DiscordCapture/`.

## Getting the APK

**Option A: GitHub, no software needed**
1. Create a new GitHub repository, private is fine.
2. Upload everything in this folder, including the hidden `.github` folder. Pushing with git is easiest. If you use the web uploader, make sure `.github/workflows/build.yml` is included.
3. Open the repository's **Actions** tab. The "Build APK" run starts on its own, or you can start it with *Run workflow*.
4. When it finishes (about 3 to 5 minutes), download **DiscordCapture-apk** from the run's page. Unzip it to get `app-debug.apk`.

**Option B: Android Studio**
Open this folder in Android Studio, let it sync, then choose **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.

## Installing and turning it on
1. Copy `app-debug.apk` to your phone and open it. Allow "install unknown apps" if your phone asks.
2. Open **Discord Capture**, tap **Open Accessibility settings**, find Discord Capture and switch it on.
   - On Android 13 and later, the switch may be greyed out with a "Restricted setting" message. To fix it, tap **Open App info**, then the **⋮** menu in the top right, then **Allow restricted settings**, and go back and switch it on.
3. A small floating panel appears.

## Using it
| Button | What it does |
|---|---|
| **REC / PAUSE** | Starts or pauses reading the screen. Scroll through the chat at a steady pace. |
| **AUTO ▲** | Scrolls up toward older messages by itself until nothing new loads. |
| **SAVE** | Writes `discord_YYYYMMDD_HHMMSS.txt` to Downloads/DiscordCapture. |
| **CLEAR** (hold) | Erases what has been captured. Use it before you start a different chat. |
| **DUMP** | Saves the raw structure of the current Discord screen. It's for troubleshooting. |
| **HIDE** | Hides the panel. To bring it back, use the app's *Show floating panel* button. |

Drag the panel by its top line.

The file lists messages oldest first, with a blank line between messages. If you scroll faster than the app can read, it writes `possible gap` at that spot.

## If the output looks wrong
Discord changes its app layout from time to time. If messages come out jumbled or merged, open a chat, tap **DUMP**, and share the `tree_….txt` file. The row-reading logic in `CaptureService.readScreen()` can then be adjusted to match.

## Notes
- The app only sees messages that Discord actually displays, so it can't capture anything you couldn't scroll to.
- The Play Store has strict rules for accessibility apps. This app is meant to be sideloaded for personal use.
