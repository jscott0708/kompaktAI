# Offline AI for Mudita Kompakt (E Ink)

## To use it
Toolchain (checked against Google's docs, Nov 2026): Android Studio with JDK 17+, Android Gradle plugin 8.13.2, Gradle 8.14.6, Kotlin 2.2.21, compileSdk 36, MediaPipe tasks-genai 0.10.35.
1. Unzip. In Android Studio choose File > Open and pick the file `build.gradle.kts` in the top folder, then "Open as Project". Let it sync (first time downloads Gradle and the Android SDK 36 pieces).
2. Phone: Settings > About > tap Build number 7x, then Settings > System > Developer options > USB debugging. Plug in, allow the prompt.
3. Press Run (green triangle), or Build > Build APK(s) and `adb install -r app-debug.apk`. The APK is small (no model inside).
4. Get the model onto the phone once. On your computer download (about 1.6 GB, Apache-2.0):
   https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task
   Open EinkChat once (so its folder exists), then:
   `adb push Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task /sdcard/Android/data/com.example.einkchat/files/builtin.task`
   Reopen the app. (Alternative: tap the button in the app and pick the file from the phone's storage.)
   Want faster, simpler answers? The 0.5B file from litert-community/Qwen2.5-0.5B-Instruct (Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task, 547 MB) works the same way.
5. Optional: set `bundleModel=true` in gradle.properties to download and bundle the model into the APK at build time (slow, 1.6 GB APK).

## What's inside
- Built-in model: Qwen2.5-1.5B-Instruct (8-bit, Apache-2.0), run on-device by MediaPipe LLM Inference. To swap it, edit the 3 lines at the top of app/build.gradle.kts. (Google's newer runtime is LiteRT-LM with .litertlm models; MediaPipe's LLM API still works and is what this app uses.)
- Its context window is only 1280 tokens, so long documents get cut off and old chat turns are dropped automatically.
- Smart (optional): put a Gemma 3n .task file named smart.task in the app's files folder (SD card or phone) and tap the model button.
- Tuned (optional): your own fine-tuned model, tuned.task, same place (see Fine-tuning).
- Think, Skills, file saving (Folder button; .xlsx/.docx/.html/.py/...), and learning (Good / Fix / Teach / Lessons) all work as before:
  see "Features" below.

## Learning without being told (implicit signals)
Every exchange is scored from what you do next, all on-device (encrypted, see Privacy):
- good: you say thanks/perfect (+0.8, handled locally, no model call), you carry on with a new request (+0.2), the answer made a file (+0.3), you paged through it (+0.1), Good button (+1).
- bad: you start with "no / wrong / I meant" (-0.7), re-ask a near-identical question within 3 min (-0.6), you hit Stop (-0.4), Fix button (-0.8), you start a New chat right away (-0.2), you switch Think on right after (-0.2).
What the app does with them:
- Score >= 0.7: the answer is saved as an automatic lesson ([aexample]). A correction you type after "no..." is saved as [afix]. Auto lessons need stronger keyword matches than ones you saved by hand, and /forget N removes any.
- Style tuning: per request type (chat/code/docs/math) a small bandit learns whether you do better with short, default or thorough answers and applies it. /signals shows the win rates.
- /export writes finetune_sft.jsonl (answers you liked) and finetune_pairs.jsonl (re-ask pairs: rejected vs chosen) to your Folder.

## Notebooks (a file that grows over time)
- **Start:** "start a notebook for notes on Dune" (also "start a file for…", "keep notes on…") creates `Notes on Dune.txt` in your Folder and makes it active.
- **Add:** "add to dune: chapter 2 was slow" or `/note chapter 2 was slow` appends a dated entry, word for word, instantly, without the model.
- **Save an answer:** after any reply, "save that to dune" appends it (and counts as a strong "good answer" signal).
- **Read:** "show dune", `/notes`, `/notes dune`; list with `/notebooks`; switch with `/notebook Dune`.
- **Use it as context:** if your question contains the notebook's name ("what did I think of the ending of Dune?"), its latest notes go into the prompt.
- Tap **Folder** first so notebooks land somewhere you can open them; otherwise they go to the app's own folder. They are plain .txt (not encrypted); only the list of titles is.
- Wording matters: "make a document about X" still asks the AI to write one; "start/keep… for X" makes a notebook.

## Privacy: everything stays on the phone
- **No network, enforced by Android:** the manifest has no permissions and explicitly strips INTERNET and other network permissions if a library adds them. The app re-checks this at every launch (/privacy; the status line shows a WARNING if it ever fails). To verify yourself: `aapt2 dump permissions app-debug.apk` should list nothing network-related.
- **Encrypted at rest:** the answer log, lessons and style model are AES-256-GCM encrypted with a key held in the Android Keystore, in app-private storage (not the SD card / USB-visible folder). If encryption is unavailable, nothing is saved. Old plain-text files from earlier versions are migrated and shredded on first launch.
- **/private** toggles private mode: nothing is logged, learned or replayed from that chat, and it exists only on screen.
- **/retention N** keeps the answer log N days (default 30; `off` = until wiped). **/wipe** then **/wipe yes** erases everything learned and destroys the key.
- Screenshots and the recents preview are blocked (**/secure** toggles). Cloud backup and device transfer are disabled. The keyboard is asked not to learn from your typing.
- **/privacy** shows the live status. **/export** now requires **/export yes** because it writes plain text outside the vault.
- Not covered: files you export, notebooks and files the app creates for you (plain files in your folder), your keyboard app's own settings, and anyone who can unlock the phone and open the app (there is no app lock yet).
- Build time: your computer downloads the model once (Gradle). The phone never does.

## Learning and tuning on the phone (no PC needed)
The phone cannot change the LLM's weights (inference-only model; training a 1.5B model needs far more RAM than 6 GB). Everything else adapts on-device:
- **Style model (trained on-device):** a small logistic-regression model, updated by SGD after every rated answer, learns from the words in your request whether you do better with short, default or thorough answers.
- **Lesson utility:** every lesson injected into a prompt is credited/blamed for how that answer went. Lessons are ranked by relevance (rare keywords count more) plus track record; auto lessons that keep hurting are dropped.
- **/tune** replays every logged answer into the style model and prunes bad lessons. It also runs by itself every 25 answers.
- **Faster:** exact answers to arithmetic ("15% of 80", "2^10"), time and date skip the model; a question you already got a good answer to is replayed instantly (not for time-sensitive questions; ask again for a fresh answer, and a rejected replay is never used again);
  prompts are capped so prefill is quicker; the "short" style stops at the first sentence end after ~600 characters.
- Signals also include: copying an answer (+0.4), "shorter" / "more detail" follow-ups steer style directly.
- /signals shows win rates and counts. /export (optional) writes data for tuning the model itself on a PC: see tools/finetune/README.md. The Tuned button loads the result.

## Install on a Mudita Kompakt (details)
Enable Developer options (Settings > About > tap Build number 7x), then Settings > System > Developer options > USB debugging.
Build the APK, then `adb install -r app-debug.apk`. To add a model by hand: `adb push tuned.task /sdcard/Android/data/com.example.einkchat/files/`
(run the app once first so the folder exists), or use the "Choose tuned.task…" button.

## If the download fails
The build still succeeds. The app then shows "Choose builtin.task…" so you can pick the model file manually, or rerun the build with internet
(model-cache/builtin.task is the file; delete a partial/bad one and rebuild).
If replies show stray tokens like <|im_start|>, set RAW_PROMPTS = true in MainActivity.kt.

## Features
- Think: on -> private <plan>, check, then answer (hidden from screen). Slower.
- Skills: assets/skills/*.md, matched by keyword; add your own in <app files dir>/skills/*.md.
- Files: the model writes ```file:name.ext blocks; the app saves them (Folder button picks any folder incl. SD; else .../files/outputs/).
  .xlsx (CSV rows; = starts a formula) and .docx (# headings, - bullets) are real Office files.
- Learning: Good saves the last answer as an example; Fix = type the correction then tap Fix; Teach / "remember: ..." = permanent rule;
  Lessons lists them, "/forget N" deletes. Stored encrypted inside the app (so no longer a plain file you can merge with the ClawBox version).
- Up/Down buttons and volume keys page the text. Screen repaints at most every 3 s while generating (LIVE_UPDATE_MS).
