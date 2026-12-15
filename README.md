# AnyClaw + Ollama

Versiune modificată a [AnyClaw](https://github.com/friuns2/openclaw-android-assistant) (licență MIT)
care rulează agenți AI de programare **cu modele locale Ollama, direct pe telefon**.

## Ce aduce în plus

- **Ollama integrat** – aplicația îl instalează și îl pornește singură (fără Termux).
- **Ecranul „Modele locale”** (butonul ⚙ Model): catalog de modele pentru coding și agenți,
  descărcare cu progres, activare, ștergere, alegerea contextului.
- **Fără cont OpenAI** în modul Ollama; OpenAI rămâne disponibil din „Setări avansate”.
- Codex CLI și OpenClaw sunt configurate automat pentru modelul activ.
- Ollama pe alt calculator din Wi-Fi: pune adresa lui în „Setări avansate”.

## Modele recomandate (telefon cu 8 GB RAM)

| Model | Mărime | Pentru |
|---|---|---|
| qwen2.5-coder:3b | ~1.9 GB | cod |
| qwen3:4b | ~2.5 GB | agenți (unelte) |
| qwen2.5-coder:1.5b | ~1.0 GB | rapid |

## Build

APK-ul se construiește automat de GitHub Actions la fiecare push pe `main`
și apare în **Releases**. Manual: tab-ul *Actions* → *Build APK* → *Run workflow*.

## Licență

MIT – vezi `LICENSE` și `THIRD_PARTY_NOTICES.md`. Proiect original: AnyClaw / OpenClaw.
