PureCam Inspector (Phase 1)

OPTION A - Android Studio
 1. File > Open > choose this PureCam folder.
 2. Wait for Gradle sync (first time takes several minutes).
 3. Plug in the phone (USB debugging on), pick it at the top, press the green Run button.

OPTION B - GitHub cloud build (no Android Studio)
 1. Create a free GitHub account, make a new repository.
 2. Upload ALL files in this folder (keep the .github folder).
 3. Open the Actions tab, wait for "Build APK" to turn green.
 4. Open the finished run, download the artifact "PureCam-debug-apk", unzip, copy the .apk to the phone, and install it.

Then open the app, tap "Copy report", and paste the text to Claude.
