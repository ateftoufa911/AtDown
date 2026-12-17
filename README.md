# AtDown

Application Android permettant d'analyser n'importe quelle page web pour lister les vidéos qu'elle contient (y compris les vidéos hébergées ou référencées sur d'autres sites), afficher leur durée, choisir le dossier de destination ainsi que la résolution, puis télécharger en **MP4 (H.264 / AAC)** via **yt-dlp** et **FFmpeg**.

## Compilation automatique (APK)
Chaque push sur `main` déclenche le workflow GitHub Actions `.github/workflows/build-apk.yml` qui compile l'APK et le publie dans **Releases** et **Actions Artifacts**.
