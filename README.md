Echo
====

Time travelling recorder for Android.
It is free/libre and gratis software.

<image width="20%" src="https://github.com/mafik/echo/raw/master/fastlane/metadata/android/en-US/images/phoneScreenshots/1.png"><image width="20%" src="https://github.com/mafik/echo/raw/master/fastlane/metadata/android/en-US/images/phoneScreenshots/2.png"><image width="20%" src="https://github.com/mafik/echo/raw/master/fastlane/metadata/android/en-US/images/phoneScreenshots/3.png"><image width="20%" src="https://github.com/mafik/echo/raw/master/fastlane/metadata/android/en-US/images/phoneScreenshots/4.png">

Download
---

* [F-Droid](https://f-droid.org/repository/browse/?fdid=eu.mrogalski.saidit)

## FAQ

### Echo stops recording! What do I do?

There is a hundred things that can cause this. Normally it shouldn't happen because Echo is displaying a notification that should keep it running at all times (notifications give apps special powers on Android), but some overzealous battery optimizations may stop it anyway. Here is a few places to check:

* Settings > Apps > Find "Echo" > App battery usage > Enable "Always allow"
* Settings > Apps > Find "Echo" > Disable "Manage app if unused"

### How to enable auto-start after reboot?

Seems simple, right? Well... Not when you want to record audio. The story is that there was a point in time when Android apps could (& some did) record users without them being aware of it. Therefore Android made it *very hard* for random apps to start recording audio without user being aware. Normally that's fine - because if Echo is in the foreground app and/or is showing a notification - that counts as "user being aware". But after reboot it's not quite possible to start Echo automatically - except if we exploit a very specific nuance of how Android tracks "foreground" state. And this requires a rather unusual permission... The "Draw over other apps" allows Echo to open an invisible foreground window which then can start the notification & regular recording. It's kind of a hack. And Android treats it as such.

So here is what you got to do:

* Open Echo & enable recording - as usual
* Click the "Settings" button
* Find the section about "Recording after restart" & click "ENABLED"
* Try to enable Echo's "Display over other apps" permission (even though it's greyed out!)
* You will see a warning explaining why it's dangerous. Fun lecture
* Go into system Settings > Apps > Find "Echo" > Click the "three dots" in the corner > "Allow restricted settings"
* Now go back to Echo & click the "ENABLED" button again
* Now you should be able to normally enable the "display over other apps" permission by flipping the toggle (it will not be greyed out any more)

Congrats - you may restart your device now. Echo may take a couple minutes after reboot to start but it should come up eventually.

Architecture
---

**SaidItFragment** the main view of the app.

**SaidItService** manages a high priority thread that records audio. The thread is a state machine that can be accessed by sending it tasks using Android's Handler (`audioHandler`).

**AudioMemory** (thread-aware but not thread-safe) manages the in-memory ring buffer of audio chunks.

Alternatives
---

* Check the forks: https://github.com/mafik/echo/forks
* https://github.com/Myzel394/Alibi
* https://github.com/infinity0/Circular-Recorder
