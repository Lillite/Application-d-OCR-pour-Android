# OmniOCR — OCR Android tout-en-un

Application Android (Kotlin + Jetpack Compose) qui combine les meilleurs moteurs OCR open-source et
propriétaires, optimisée pour les smartphones haut de gamme (testée pour OnePlus 15 / arm64).

## Moteurs

| Moteur | Origine | Points forts | Hors-ligne |
|---|---|---|---|
| **Auto** | ML Kit + PaddleOCR en parallèle, fusion ligne à ligne | Meilleur compromis vitesse/précision | ✅ |
| **Fusion (précision max)** | ML Kit + PaddleOCR + Tesseract, vote de consensus (type ROVER) | Documents difficiles | ✅ |
| **Google ML Kit v2** | `com.google.mlkit:text-recognition*` | Ultra-rapide, Latin/Chinois/Japonais/Coréen/Devanagari | ✅ |
| **PaddleOCR PP-OCRv5** | [PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) via [RapidOCR](https://github.com/RapidAI/RapidOCR) ONNX + ONNX Runtime | État de l'art open-source, texte incliné/courbé, 13 familles de langues | ✅ |
| **Tesseract 5 LSTM** | [tesseract4android](https://github.com/adaptech-cz/Tesseract4Android) (OpenMP) | 120+ langues, documents imprimés | ✅ |
| **Claude Vision** | API Anthropic (clé personnelle) | Manuscrit, tableaux, sortie Markdown | ☁️ |

Le pipeline PaddleOCR (détection DBNet → orientation des lignes → reconnaissance SVTR + CTC) est
réimplémenté nativement en Kotlin avec ONNX Runtime + OpenCV (CPU multi-cœurs, XNNPACK ou NNAPI).

## Fonctionnalités

- **Caméra** avec texte en direct superposé (CameraX + ML Kit), flash, figer/copier, capture haute qualité
  et recadrage automatique de la feuille.
- **Scanner de documents** Google (détection des bords, correction de perspective, multi-pages, filtres).
- **Import** d'images (multi-sélection), **PDF** multi-pages (rendu 300 DPI), et **partage** depuis
  n'importe quelle application (« Extraire le texte (OCR) »). **Tuile réglages rapides** « OCR ».
- **Prétraitement OpenCV** : redressement (deskew), CLAHE, débruitage, netteté, binarisation adaptative
  robuste aux ombres, agrandissement, rotation, recadrage perspective.
- **Orientation de page automatique** (photo prise de côté ou à l'envers) via le vote du classifieur de lignes.
- **Analyse de mise en page** : XY-cut récursif (colonnes, régions), normalisation de l'angle,
  paragraphes, tabulations pour tableaux/formulaires, option « reflow » des paragraphes (césures).
- **Résultat** : texte éditable, zones de texte colorées par confiance sur l'image (toucher = copier, zoom),
  statistiques, langue détectée.
- **Outils** : détection d'e-mails, téléphones, liens, IBAN (validés), dates, montants, SIRET, Wi-Fi…
  avec actions (appeler, écrire, ouvrir, ajouter à l'agenda, créer un contact) ; QR codes / codes-barres ;
  **traduction hors-ligne** (ML Kit, 50+ langues) ; **lecture à voix haute**.
- **Relance** d'une page avec un autre moteur et d'autres réglages d'image.
- **Export** : TXT, Markdown, **PDF consultable** (image + couche texte invisible alignée), Word (.docx),
  JSON (coordonnées + confiance), CSV.
- **Historique** local avec recherche plein texte, épinglage, renommage.
- **Gestionnaire de modèles** : modèles PaddleOCR supplémentaires (coréen, cyrillique, arabe, devanagari,
  grec, thaï, tamoul, télougou, modèles « server ») et langues Tesseract (fast/best) téléchargés à la demande.
- Material You (couleurs dynamiques), thème clair/sombre.

## Compiler

Prérequis : JDK 17+, Android SDK (platform 36). Les modèles PP-OCRv5 inclus (~30 Mo) sont téléchargés
automatiquement au premier build depuis le model zoo RapidOCR.

```bash
./gradlew assembleRelease
# APK : app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```

L'APK release est signé avec la clé de debug (pratique pour l'installation manuelle). Remplacez-la par
votre propre clé pour une distribution.

## Confidentialité

Tous les moteurs sauf Claude Vision fonctionnent 100 % sur l'appareil. L'image n'est envoyée à l'API
Anthropic que si vous choisissez explicitement le moteur Claude Vision. La clé API est stockée dans les
préférences privées de l'application.

## Licences des composants

ML Kit (conditions Google), PaddleOCR / RapidOCR (Apache-2.0), ONNX Runtime (MIT), Tesseract (Apache-2.0),
tesseract4android (Apache-2.0), OpenCV (Apache-2.0), CameraX / Jetpack (Apache-2.0).
