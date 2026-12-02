# TalkBack Focus Service

Petit service d'accessibilité Android qui permet de déplacer le focus TalkBack vers un élément visible à la demande, au moyen d'un Intent de diffusion (Broadcast).

## Compatibilité

- Android 8.0 (API 26) et versions ultérieures.
- Compilation avec Android SDK 34.
- Cible Android 14 (API 34).
- Application ID : `com.perso.talkbackfocus`.

## Installation et activation

1. Installez l'APK.
2. Ouvrez les paramètres d'accessibilité d'Android.
3. Activez **TalkBack Focus** dans la liste des services installés.
4. Laissez le service activé lorsque vous souhaitez envoyer des commandes depuis MacroDroid.

Le récepteur de diffusion est actif tant que le service d'accessibilité est connecté.

## Utilisation avec MacroDroid

Créez une action **Envoyer un Intent**, puis réglez les champs comme suit :

| Champ | Valeur |
|---|---|
| Cible | **Diffusion (Broadcast)** |
| Action | `com.perso.talkbackfocus.ACTION_FOCUS` |
| Nom du package | `com.perso.talkbackfocus` |

Ajoutez ensuite l'extra obligatoire suivant :

| Nom | Type | Valeur |
|---|---|---|
| `text` | Chaîne (String) | Le mot ou la phrase à encadrer |

La recherche du texte est **insensible à la casse** et partielle par défaut : par exemple, `envoyer` peut trouver un élément dont le libellé contient « Envoyer ».

### Extras facultatifs

| Nom | Type | Valeur et comportement |
|---|---|---|
| `id` | Chaîne (String) | Identifiant technique de la vue, par exemple `com.whatsapp:id/send`. Lorsqu'il est fourni, il est utilisé à la place de la recherche par texte. |
| `exact` | Booléen (Boolean) | Mettez `true` pour exiger que le texte corresponde exactement au libellé de l'élément, au lieu d'une recherche partielle. Valeur par défaut : `false`. |
| `index` | Entier (Integer) | Indice de l'occurrence à sélectionner, en commençant à zéro. `0` sélectionne la première occurrence (valeur par défaut), `1` la deuxième et `2` la troisième. |

Pour utiliser un identifiant de vue, l'extra `id` peut être envoyé seul : l'extra `text` n'est alors pas nécessaire. Si les deux sont renseignés, l'identifiant `id` est prioritaire.

## Compilation sur GitHub

Le workflow **Android build** est lancé automatiquement lors d'un push sur `main`. Il peut également être lancé manuellement depuis l'onglet **Actions**.

Dans les paramètres du dépôt (**Settings → Secrets and variables → Actions**), configurez les quatre valeurs suivantes comme secrets ou variables du dépôt :

- `SIGNING_KEY` : contenu du fichier keystore encodé en Base64 (JKS ou keystore Android).
- `ALIAS` : alias de la clé de signature.
- `KEY_PASSWORD` : mot de passe de la clé.
- `KEY_STORE_PASSWORD` : mot de passe du keystore.

Le workflow accepte ces valeurs depuis les secrets GitHub ou, à défaut, depuis les variables GitHub. Il ne publie pas le keystore dans le dépôt. L'APK signé est disponible dans les artefacts du workflow sous le nom **TalkBackFocusService-release**.

Le workflow utilise JDK 17, Gradle 8.2.1 et Android Gradle Plugin 8.2.2.
