# Glass Launcher

A home screen app with brown tinted glass icons. Android 10 or newer; one-colour symbols need Android 13.

## Safety
The app asks for no permissions, has no internet access and uses no third-party libraries.

Open it as a normal app first. Make it your home app only once it works well.
To go back: Settings > Apps > Default apps > Home app (pull down the notification shade and tap the gear to reach Settings).
You can also uninstall it from Settings > Apps.

Not yet supported: screen readers, work-profile apps, widgets, folders, dock.

## Push it
Create an empty repository on GitHub, then in this folder:

    git init
    git add .
    git commit -m "First version"
    git branch -M main
    git remote add origin https://github.com/YOUR-NAME/glass-launcher.git
    git push -u origin main

## Install it
Open the repository's Actions tab, pick the latest run and download `glass-launcher-apk`.
Unzip it, open the APK on your phone and allow the install. Open it and try it before choosing it as your home app.
Uninstall the old copy before installing a newer build.

Long-press an icon to try its other styles. Long-press the very top of the screen to pick a wallpaper.
