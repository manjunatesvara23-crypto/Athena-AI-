# Athena AI
A private AI workspace app for Android: workspaces, document chat and agent tools.

## Build the APK
**GitHub (no computer tools needed):** put these files, including the `.github` folder, at the root of a repository. Open Actions, run "Build APK", then download `athena-ai-apk`.

**Android Studio:** open the folder and use Build > Build APK.

## Set up
Tap the model name under the message box, pick a provider, enter your API key, load the model list and save.
For Ollama or LM Studio, use your computer's network address and let the server accept network connections.

## On-device models
Settings > On this phone, then import a `.litertlm` file. Uses Google's LiteRT-LM. Text only.

## Notes
- API keys and chats are stored in the app's private storage and are not included in backups.
- Plain `http://` is allowed for local model servers. Use `https://` for anything on the internet.
- Without a Tavily key, web search reads DuckDuckGo's HTML page, which may block requests.
