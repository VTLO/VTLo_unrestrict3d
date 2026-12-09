<div align="center">

<img src="src/assets/vtlop3n-dark-v2.png" alt="VTLOp3n_local logo" width="120" />

# VTLOp3n_local

**Un assistant IA privé qui tourne entièrement sur ton téléphone Android.**

Discute avec des modèles de langage locaux, avec voix et outils, sans compte ni cloud.

</div>

---

## Fonctions

- Inférence 100 % locale de modèles GGUF (CPU, GPU OpenCL/Adreno, NPU Qualcomm Hexagon)
- Import de modèles depuis Hugging Face ou depuis un fichier local
- Voix : reconnaissance vocale (Whisper) et synthèse vocale on-device
- Outils et agents utilisables par les modèles
- Benchmark intégré (tokens/s, mémoire)
- Interface localisée en 16 langues

## Compiler l'APK

Prérequis : Node (voir `.nvmrc`), Yarn, JDK 17, Android SDK + NDK.

```bash
git clone https://github.com/VTLO/VTLo_unrestrict3d
cd VTLo_unrestrict3d
nvm use
yarn install
cp .env.example .env          # puis renseigne les valeurs utiles
yarn android                  # build + lancement sur appareil/émulateur
yarn build:android            # APK debug (android/app/build/outputs)
```

Pour un build signé, fournis ton propre keystore dans `android/app/` (ignoré par git) et configure `android/app/build.gradle`.

## Licence

MIT, voir [LICENSE](LICENSE).
