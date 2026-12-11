# Triovision FolderSync

Sign in to OneDrive, paste a destination path, tick any number of phone folders at once, tap Upload.
Every selected folder is created inside the path you gave and uploaded with its subfolders.
Files stream straight to OneDrive - nothing is copied or stored on the phone.

## Azure app registration (already done)
Client ID / Tenant ID are in `app/build.gradle.kts`. Redirect URI `folderbridge://auth`
(Mobile and desktop applications), Allow public client flows = Yes.
Sign-in permissions requested: `Files.ReadWrite.All`, `offline_access`, `User.Read`
(same set as the earlier build that did not need admin approval).

## Build
Android Studio: open folder -> Build -> Build APK(s), or push to GitHub and use the Actions workflow.
Uninstall any older copy first if Android says the app can't be installed (different signing key).

## First run
Sign in -> "Allow" file access (Android settings page: switch on) -> Browse and select folders -> Upload.
