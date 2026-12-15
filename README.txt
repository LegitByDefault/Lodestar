Lodestar - build instructions

1. Unzip this folder on your laptop.
2. Sign in at github.com (free account). Click + (top right) > New repository.
   Name it lodestar, keep it Public, click Create repository.
3. On the new repo page click "uploading an existing file".
   Open the unzipped folder, select EVERYTHING inside it (including the hidden-looking
   .github folder) and drag it into the browser. Click Commit changes.
   If the .github folder did not upload: Add file > Create new file, type
   .github/workflows/build.yml as the name, paste in the text of build.yml, commit.
4. Click the Actions tab. "Build APK" runs by itself (about 5 minutes). Click the run.
5. At the bottom under Artifacts, click Lodestar-apk. A zip downloads; the APK is inside.
6. Move the APK to your phone (USB, email, Drive), tap it, allow "install unknown apps".
   If Play Protect warns, choose Install anyway.
If the run shows a red X, copy the error text and send it back.
