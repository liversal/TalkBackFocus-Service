# TalkBack Focus Service

Service d'accessibilité Android permettant de déplacer le focus TalkBack vers un élément visible à la demande, au moyen d'un Intent de diffusion (Broadcast).

## Compatibilité

- Android 8.0 (API 26) et versions ultérieures.
- Compilation avec Android SDK 34.
- Cible Android 14 (API 34).
- Identifiant de l'application et package Java : `com.liversal.talkbackfocus`.

## Installation et activation

1. Installez l'APK.
2. Ouvrez les paramètres d'accessibilité d'Android.
3. Activez **TalkBack Focus** dans la liste des services installés.
4. Laissez le service activé lorsque vous souhaitez envoyer des commandes depuis MacroDroid.

Le récepteur de diffusion est enregistré tant que le service d'accessibilité est connecté.

## Utilisation avec MacroDroid

Créez une action **Envoyer un Intent**, puis réglez les champs comme suit :

| Champ | Valeur |
|---|---|
| Cible | **Diffusion (Broadcast)** |
| Action | `com.liversal.talkbackfocus.ACTION_FOCUS` |
| Nom du package | `com.liversal.talkbackfocus` |

Ajoutez ensuite l'extra obligatoire suivant :

| Nom | Type | Valeur |
|---|---|---|
| `text` | Chaîne (String) | Le mot ou la phrase à encadrer |

La recherche du texte est **insensible à la casse** et partielle par défaut : par exemple, `envoyer` peut trouver un élément dont le libellé contient « Envoyer ».

### Extras facultatifs

| Nom | Type | Valeur et comportement |
|---|---|---|
| `id` | Chaîne (String) | Identifiant technique de la vue, par exemple `com.whatsapp:id/send`. Lorsqu'il est fourni, il est utilisé à la place de la recherche par texte. |
| `exact` | Booléen (Boolean) | Mettez `true` pour exiger une correspondance exacte du libellé, au lieu d'une recherche partielle. Valeur par défaut : `false`. |
| `index` | Entier (Integer) | Indice de l'occurrence à sélectionner, en commençant à zéro. `0` sélectionne la première occurrence (valeur par défaut), `1` la deuxième et `2` la troisième. |

L'extra `id` peut être envoyé seul : dans ce cas, l'extra `text` n'est pas nécessaire. Si les deux sont renseignés, l'identifiant `id` est prioritaire.

## Compilation et signature sur GitHub

Le workflow **Android build** se lance automatiquement lors d'un push sur `main`. Il peut également être lancé manuellement depuis l'onglet **Actions**.

Dans **Settings → Secrets and variables → Actions**, configurez les quatre valeurs suivantes. Le workflow accepte chaque valeur depuis les Secrets ou, à défaut, depuis les Variables du dépôt :

- `SIGNING_KEY` : fichier keystore encodé en Base64 (JKS ou keystore Android).
- `ALIAS` : alias de la clé de signature.
- `KEY_PASSWORD` : mot de passe de la clé.
- `KEY_STORE_PASSWORD` : mot de passe du keystore.

Le keystore est décodé dans le répertoire temporaire du runner GitHub Actions et n'est jamais ajouté au dépôt. L'APK release signé est publié dans l'artefact **TalkBackFocusService-release** du workflow.

Environnement de compilation : JDK 17, Gradle 8.2.1, Android Gradle Plugin 8.2.2 et Android SDK 34.
