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

## OCR de vidéo (vieilles émissions, VHS, génériques, écrans d'ordinateur)

Module conçu pour les sources très dégradées, avec export **SRT / WebVTT horodaté** :

1. **Décodage matériel** séquentiel (MediaCodec), échantillonnage 2/4/8 images/s, zone ciblée
   (sous-titres, haut, centre, image entière, personnalisée) avec aperçu, désentrelacement.
2. **Pré-débruitage glissant** : chaque image est moyennée avec ses voisines montrant le même texte,
   **alignées sur les traits du texte** (corrélation de phase sur top-hat → corrige le tremblement VHS
   sans se faire piéger par un fond qui bouge).
3. **Fusion temporelle** : à la fin de chaque sous-titre, toutes ses images sont alignées et moyennées
   (bruit ÷ √N, le fond mobile devient flou, le texte reste net), puis lues à **3 échelles**.
4. **Vote caractère par caractère** (ROVER) entre toutes les lectures, les lectures fusionnées pesant plus.
5. **Correction par dictionnaire FR/EN** construit sur OpenSubtitles (élisions, accents perdus, 1 à 2
   fautes), qui ne touche jamais un mot lu de façon concordante ni un nom propre.
6. Suppression des images figées déjà lues, fusion des fragments, élimination des lectures parasites.
7. Traitement dans un **service au premier plan** (continue écran éteint), notification de progression.

Mesures sur une vidéo de test synthétique (SD entrelacée, bruit, tremblement, bavure chroma, compression) :

| Source | Lecture image par image | OmniOCR vidéo |
|---|---|---|
| « Très mauvaise » (bruit σ=22, 360×288) | 1,4 % d'erreurs | **0 %** |
| « Catastrophique » (bruit σ=38, 320×240), zone sous-titres | 26,8 % | **≈ 6 %** |
| Terminal DOS vert sur noir, catastrophique | illisible | 2 caractères faux |

Conseil : sur une source très bruitée, ciblez la zone (« Sous-titres ») plutôt que l'image entière.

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

## Télécharger

L'APK est compilé automatiquement par GitHub Actions :
- onglet **Releases** du dépôt : une Release `v<version>` par version de l'app ;
- ou onglet **Actions** → dernier build réussi → artefact `OmniOCR-x.y.z`.

Pour publier une nouvelle version : changer `versionName` (et `versionCode`) dans
`app/build.gradle.kts` puis pousser sur `main` — le tag et la Release sont créés automatiquement.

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
tesseract4android (Apache-2.0), OpenCV (Apache-2.0), CameraX / Jetpack (Apache-2.0),
listes de fréquences FrequencyWords / OpenSubtitles (CC-BY-SA-4.0).
