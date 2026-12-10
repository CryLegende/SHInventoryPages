<div align="center">

<img src="assets/logo.png" alt="SkyHand" width="140">

# SHInventoryPages

*Pages d'inventaire supplémentaires, données par commande dans n'importe quel ordre, sauvegardées en base de données.*

<img src="https://img.shields.io/badge/Paper-26.3-f2a900?style=for-the-badge" alt="Paper 26.3"> <img src="https://img.shields.io/badge/Java-25-e76f00?style=for-the-badge" alt="Java 25"> <img src="https://img.shields.io/badge/SkyHand-Opale-3aa655?style=for-the-badge" alt="SkyHand Opale">

</div>

---

## Présentation

Pages d'inventaire supplémentaires, données par commande dans n'importe quel ordre, sauvegardées en base de données.

- **Pages obtenues** : chaque joueur a les pages de base (`inventory.default_pages`) plus les pages qu'il a obtenues, gardées en base (`shinventorypages_extra_pages`) et plafonnées par `inventory.max_possible_pages`. `/shinventorypages pages add <joueur> [n]` ajoute des pages sans ordre d'obtention : deux récompenses d'une page donnent deux pages, quelle que soit celle reçue en premier. Le joueur voit sa nouvelle page dès l'écriture en base (sélecteur, menu ouvert, message), connecté ou non au moment de la commande ; aucune permission n'est relue. Une page retirée garde son contenu, cachée sous son numéro, et le rend quand elle est redonnée.
- **Débordement multi-piles** : un objet donné à un joueur dont l'inventaire porté est plein (`/give`, reste d'un don de plugin à ses pieds, reste qu'un plugin de ramassage automatique comme `/tpdrops` lui pose aux pieds) est découpé selon sa taille de pile (`max_stack_size` compris) et rangé dans les pages suivantes : piles partielles puis emplacements vides, page par page. Rien n'est jamais rangé deux fois ni perdu : ce qui ne tient nulle part est mis de côté (dons adressés au joueur) ou reste au sol (le reste). Décidé avant WildStacker, qui n'empile que le reste ; les piles gérées par WildStacker (quantité cachée) ne sont jamais touchées. Le butin d'un bloc cassé reste là où était le bloc (`overflow.capture_broken_block_drops: false`, valeur par défaut) : rien n'arrive à distance dans l'inventaire ni dans les pages sans ramassage automatique ; `true` le range dans les pages même quand le joueur mine à distance.
- **Messages du débordement** : une ligne dans le chat quand des objets commencent à partir dans une autre page (« vos objets vont maintenant en page 2 »), puis la barre d'action compte les objets rangés tant que ça dure (`+37 rangé(s) en page 2`). Miner avec un inventaire plein n'écrit donc plus une ligne toutes les trois secondes. La ligne du chat revient après `overflow.notice_cooldown_ticks` sans débordement (5 minutes par défaut). Toutes les pages pleines : une ligne dans le chat une fois, puis la barre d'action. Même comportement pour les objets tombés d'un bloc, ramassés au sol et donnés par un plugin (API `addItems`).
- **Objets mis de côté** : un don adressé au joueur (propriétaire fixé comme par `/minecraft:give`, objets rendus par ce plugin, ou objet qu'un plugin de `overflow.set_aside.plugins` pose à ses pieds, comme le reste d'un `/give` d'Essentials) qui ne tient ni dans l'inventaire porté ni dans les autres pages ne reste pas au sol : il attend dans une liste du joueur, en base, et arrive tout seul dès qu'une place se libère (inventaire porté puis pages, toutes les `delivery_interval_ticks`). Le joueur est prévenu quand ses objets sont mis de côté (une ligne dans le chat, puis la barre d'action) et quand ils arrivent. Jamais livrés pendant une mort ni dans un inventaire qui appartient à un autre plugin (monde interdit, parcours). Le butin du monde (minage, `/tpdrops`, créatures) n'est jamais mis de côté. Au plus `max_stacks` piles par joueur ; base injoignable à l'arrêt : la liste est gardée dans `unsaved/aside/` et reprise à la connexion suivante.
- **Ramassage vers les pages** : un objet au sol que le joueur touche alors que son inventaire porté n'en peut rien prendre (butin d'une créature, objet jeté, pile empilée par WildStacker) est rangé dans ses autres pages au lieu de rester au sol. Les règles de ramassage de l'île (SuperiorSkyblock2) et le drapeau `item-pickup` des régions WorldGuard s'appliquent comme au ramassage normal. WildStacker relit la quantité de la pile après le ramassage : rien n'est compté deux fois.
- **Sauvegardes des joueurs** : un seul enregistrement compressé (GZIP) par sauvegarde, en base (`shinventorypages_history`), avec tout ce qu'un joueur porte : inventaire porté, armure, main secondaire, toutes les pages, coffre de l'End, niveau et progression d'expérience, santé, faim et position. Prises à la connexion, à la déconnexion, à chaque changement de monde, à la mort, toutes les 30 minutes, sur demande du staff, avant une vente de toutes les pages (`/sell allpages` de SHSell) et avant toute restauration ; le nombre gardé par cause est réglable (`history.max_copies.*`, 18 par défaut, 27 pour les manuelles), avec une durée de garde (`history.retention_days`). Une sauvegarde identique à la précédente, ou d'un joueur qui ne porte rien, n'est pas gardée. Les objets sont clonés sur le fil du joueur ; l'encodage, la compression, l'écriture et le nettoyage se font sur un fil dédié, jamais sur un fil de jeu. Les anciennes copies (pages seules) restent lisibles.
- **Menus des sauvegardes** (`/sauvegardes <joueur>`, charte des menus SkyHand) : la liste (la plus récente d'abord, icône par cause, « il y a 2 h », monde, objets, niveau d'expérience), puis une sauvegarde : inventaire porté, armure et main secondaire, et des boutons pour les pages, le coffre de l'End, l'expérience et « Se téléporter à cette position ». Avec `shinventorypages.history.restore` : un clic sur un objet en donne une copie, et on peut rendre l'inventaire porté (ses 36 emplacements retournent dans la page qu'ils occupaient, l'armure et la main secondaire sont remplacées), une page, le coffre de l'End ou l'expérience, **à un joueur connecté seulement**. Chaque restauration demande une confirmation (dialogue, clients 1.21.6 et plus) avec une justification obligatoire, écrite dans SHLogs (fichier `sauvegardes`) avec le staff, le joueur et la sauvegarde ; le contenu actuel du joueur est remplacé, jamais complété (aucun doublon), après une sauvegarde « Avant une restauration » écrite et validée d'abord (toujours, même si `history.max_copies.restore` vaut 0) ; refusé si le joueur a changé entre-temps, si la page est verrouillée ou n'existe pas.
- **Menu des pages** (`/pages`, ou shift + clic sur le sélecteur) : une case par page, avec ses emplacements occupés et ses objets les plus nombreux ; un clic gauche porte la page. Le menu reste ouvert : l'inventaire du joueur, affiché en dessous, devient celui de la page et s'utilise comme devant un coffre (rien ne peut entrer dans le menu ni en sortir). Les pages pas encore débloquées sont affichées grisées. Au survol du sélecteur, les touches 1 à 9 portent directement la page de ce numéro, et `/pages <numéro>` fait de même. Le clic molette n'est pas utilisé : le client ne l'envoie au serveur qu'en mode créatif.
- **Réglages de chaque page par le joueur** (clic droit sur une page du menu) : une **icône**, prise sur un objet de son inventaire sans le consommer, un **nom**, saisi dans un dialogue (clients 1.21.6 et plus) et affiché tel quel sur le sélecteur et dans le menu, et la **réserve**, qui sort la page du rangement automatique (débordement, ramassage vers les pages, dons des plugins) tant qu'elle n'est pas portée. Quand la page est portée, le sélecteur prend l'apparence de son icône (modèle d'objet, texture d'une tête) tout en restant l'objet de `switcher_item.material` : aucun plugin, aucune recette, aucune vente ne peut le prendre pour l'objet qu'il imite. Un client antérieur à la 1.21.4 voit le sélecteur par défaut ; dans le menu, l'icône est le vrai objet, visible par tous.
- **Rendu du dialogue du nom** : le titre est la première ligne du texte (la barre de titre ne garde que l'icône d'avertissement du client) et le joueur est aveuglé (effet Cécité) tant que le dialogue est affiché, le texte se lit sur fond noir. L'effet est retiré dès que le joueur clique un bouton du dialogue, sinon dès qu'il tourne la caméra, se déplace ou ouvre un inventaire ; un joueur déjà aveugle pour une autre raison n'est pas touché. Option `blind_during_dialogs` (`true` par défaut).
- **Sélecteur verrouillé** : aucun clic, glisser, touche, échange de main, jet, pose, cadre, artisanat ou entonnoir ne le déplace ; il porte le numéro de la page que représente l'inventaire porté (reprise exacte après un arrêt brutal ou une restauration d'inventaire).
- **Stockage** : chaque page encodée par `ItemStack#serializeAsBytes` (NBT complet, composants et PDC conservés), anciennes lignes toujours lues ; seules les pages modifiées sont écrites, hors du thread principal, dans l'ordre par joueur. Base injoignable au départ d'un joueur : nouveaux essais puis copie dans `unsaved/`, reprise automatique à sa connexion suivante.

Utilisé sur : **Opale**.

## Dépendances

- Optionnelles : `SHLogs` (journal des restaurations ; sans lui, la console), `ViaVersion` (version du client, pour les dialogues), `PlaceholderAPI`, `WorldGuard` (drapeau `item-pickup` respecté par le ramassage vers les pages), `SHNetwork` et `HuskSync` (mode réseau)

## Mode réseau

Avec **SHNetwork** installé (et `reseau.actif: true`, valeur par défaut), plusieurs serveurs de jeu partagent les pages d'un joueur. Il faut une base MariaDB ou MySQL, la même (`database.mysql`) sur tous les serveurs, et **HuskSync** pour l'inventaire porté : la page portée vit dans l'inventaire du joueur, que HuskSync synchronise, les autres pages sont dans la base.

Trois mécanismes se complètent, le plugin attend les deux premiers avant de lire quoi que ce soit :

- **Barrière de SHNetwork** (les pages en base) : au départ d'un joueur, l'écriture de ses pages est inscrite auprès de SHNetwork, qui ne publie « sauvegardé » qu'une fois cette écriture validée (ou en échec). Le serveur d'arrivée attend cette confirmation avant de lire les pages, jusqu'à `reseau.attente-max-secondes` (serveur de départ arrêté brutalement : il charge alors les pages telles que la base les a).
- **Verrou de HuskSync** (l'inventaire porté) : HuskSync verrouille le joueur à son arrivée et lui applique son inventaire (page portée et sélecteur compris) dès que le serveur de départ l'a enregistré. Les deux plugins n'ont aucun verrou en commun, ils se déclenchent séparément au même départ. Le plugin attend l'événement de fin de synchronisation de HuskSync avant de lire le sélecteur de l'inventaire porté et de capturer la page portée : le faire avant prendrait l'inventaire local périmé pour la page portée, qui serait ensuite écrite en base. Si HuskSync ne termine pas en `reseau.attente-husksync-secondes`, le joueur est déconnecté sans que ses pages soient chargées (comme quand la base est injoignable).
- **Version de session** (une écriture périmée est refusée) : chaque chargement augmente `shinventorypages_sync.version` dans la même transaction que la lecture des pages. Chaque écriture relit cette ligne sous verrou et n'est acceptée que si la version est celle de son chargement. Une écriture d'un serveur que l'autre a dépassé (barrière expirée pendant une panne de base, par exemple) est refusée et gardée dans `unsaved/` sous un fichier `.superseded`, jamais reprise toute seule (`/shinventorypages recover <fichier> force` après examen).

À l'arrêt d'un serveur, la tâche de départ confiée à SHNetwork capture et écrit les pages de chaque joueur encore connecté avant que le serveur n'annonce son départ : un joueur renvoyé tout de suite sur l'autre serveur y retrouve ses pages à jour.

Copies de secours : l'écriture d'un départ est réessayée pendant `performance.end_of_session_retry_seconds`, puis copiée dans la table `shinventorypages_unsaved` (lisible par tous les serveurs), ou sur disque si la base ne répond pas. Une copie porte la version de la session qui l'a produite et n'est reprise à la connexion que si aucun autre serveur n'a repris le joueur depuis.

Tables (créées au démarrage, ou à la main avec `sql/schema.sql`) : `shinventorypages_sync` et `shinventorypages_unsaved`, dans la base des pages. Sans SHNetwork, ou avec SQLite, rien n'est créé ni lu.

## API

`SHInventoryPages#getApi()` ou `Bukkit.getServicesManager().load(ISHInventoryPagesAPI.class)` (thread principal) :

| Méthode | Rôle |
|---|---|
| `addItems(player, items...)` | à la place d'`Inventory#addItem` : inventaire porté puis pages suivantes ; rend les restes |
| `removeItems(player, items...)` / `countItems(player, item)` | sur l'inventaire porté et les pages accessibles |
| `takeFromStoredPages(player, item, amount)` | retire au plus une pile d'un objet des autres pages (jamais de l'inventaire porté, pages réservées sautées) et la rend avec le numéro de la première page touchée, pour remplir un emplacement de l'inventaire porté |
| `getFreeSpace(player, item)` | place restante sur toutes les pages |
| `applyToStoredPages(player, operation, action)` | applique une opération faite pour l'inventaire porté (vente de tout, tri...) à chaque autre page, posée le temps d'un tick comme inventaire porté ; sauvegarde du joueur juste avant |
| `blockPageSwitching` / `unblockPageSwitching` | fige les pages (parcours, mini-jeux) |
| `PlayerPageSwitchEvent` / `PlayerItemsStoredEvent` | changement de page (annulable sauf forcé), objets rangés dans une page |

## Commandes

| Commande | Alias | Description | Permission |
|---|---|---|---|
| `/pages` | `/page` | Menu des pages : clic gauche pour porter une page, clic droit pour son icône, son nom et sa réserve. | `shinventorypages.menu`, réglages : `shinventorypages.menu.customize` |
| `/pages <numéro>` | `/page` | Porte directement cette page. | `shinventorypages.menu` |
| `/shinventorypages reload` | `/ship` | Recharge réglages et messages (pas la base ni la section `reseau`) ; un fichier invalide annule le rechargement. | `shinventorypages.admin.reload` |
| `/shinventorypages saveall` | `/ship` | Écrit les pages de tous les joueurs. | `shinventorypages.admin.saveall` |
| `/shinventorypages info <joueur>` | `/ship` | Pages d'un joueur : contenu, pages cachées et illisibles. | `shinventorypages.admin.info` |
| `/shinventorypages recover <fichier> [force]` | `/ship` | Réimporte un fichier de `unsaved/` (joueur hors ligne). Mode réseau : refuse un fichier d'une session dépassée par un autre serveur, sauf `force`. | `shinventorypages.admin.recover` |
| `/shinventorypages pages add <joueur> [n]` | `/ship` | Donne `n` pages en plus (1 sans `n`), joueur connecté ou non (déjà venu) ; effet immédiat. | `shinventorypages.admin.pages` |
| `/shinventorypages pages remove <joueur> [n]` | `/ship` | Retire `n` pages obtenues (1 sans `n`) ; une page retirée garde son contenu, cachée. | `shinventorypages.admin.pages` |
| `/shinventorypages pages set <joueur> <n>` | `/ship` | Met le joueur à `n` pages au total. | `shinventorypages.admin.pages` |
| `/shinventorypages pages show <joueur>` | `/ship` | Nombre de pages du joueur, dont pages obtenues. | `shinventorypages.admin.pages` |
| `/shinventorypages aside <joueur>` | `/ship` | Objets mis de côté d'un joueur (inventaire et pages pleins), connecté ou non (déjà venu). | `shinventorypages.admin.aside` |
| `/shinventorypages history <joueur>` | `/ship` | Comme `/sauvegardes <joueur>`. | `shinventorypages.history` |
| `/sauvegardes <joueur>` | `/irp`, `/inventaires` | Sauvegardes d'un joueur, connecté ou déjà venu : voir, copier un objet, se téléporter, rendre. | `shinventorypages.history` (`.restore` pour copier et rendre) |
| `/sauvegardes sauver <joueur>` | `/irp`, `/inventaires` | Une sauvegarde de plus d'un joueur connecté, à la main. | `shinventorypages.history.restore` |

Sélecteur : clic droit = page suivante, clic gauche = page précédente, shift + clic = menu des pages, touche 1 à 9 au survol = page de ce numéro.

Chaque sous-commande d'administration a sa permission ; sans argument, une ligne d'usage ne liste que celles que l'expéditeur peut utiliser.

## Permissions

| Permission | Description | Par défaut |
|---|---|---|
| `shinventorypages.*` | Toutes les permissions du plugin. | `op` |
| `shinventorypages.admin` | Toutes les sous-commandes d'administration (parent des six suivantes) | `op` |
| `shinventorypages.admin.reload` | `/shinventorypages reload`. | `false` |
| `shinventorypages.admin.saveall` | `/shinventorypages saveall`. | `false` |
| `shinventorypages.admin.info` | `/shinventorypages info`. | `false` |
| `shinventorypages.admin.recover` | `/shinventorypages recover`. | `false` |
| `shinventorypages.admin.pages` | `/shinventorypages pages`. | `false` |
| `shinventorypages.admin.aside` | `/shinventorypages aside`. | `false` |
| `shinventorypages.history` | Ouvre les sauvegardes d'un joueur (`/sauvegardes <joueur>`, `/shinventorypages history <joueur>`) et s'y téléporte | `op` |
| `shinventorypages.history.restore` | Copier un objet, rendre l'inventaire porté, une page, le coffre de l'End ou l'expérience à un joueur connecté, `/sauvegardes sauver` | `op` |
| `shinventorypages.menu` | Menu des pages (`/pages`, shift + clic sur le sélecteur) et `/pages <numéro>` | `true` |
| `shinventorypages.menu.customize` | Icône, nom et réserve de chaque page, depuis le menu | `true` |

## Configuration

Fichiers par défaut, avec des valeurs d'exemple. Cliquez sur un fichier pour l'ouvrir :

<pre>
plugins/SHInventoryPages/
├── <a href="src/main/resources/config.yml">config.yml</a>
└── <a href="src/main/resources/messages.yml">messages.yml</a>
</pre>

La table des sauvegardes (`shinventorypages_history`) est créée, et ses colonnes `fmt`, `world`, `xp_level` et `payload` ajoutées aux anciennes bases, au démarrage. Tables des pages obtenues (`shinventorypages_extra_pages`), du mode réseau et des réglages de pages (`shinventorypages_page_settings`), créées au démarrage : <a href="sql/schema.sql">sql/schema.sql</a>. Sans cette dernière, seuls l'icône, le nom et la réserve des pages manquent.

## Compilation

Java 25 et Maven :

```bash
mvn clean package
```

Le jar est généré dans `target/`.

---

<div align="center">

<sub>Développé par <b>Cry_Legende</b> pour le serveur <b>SkyHand</b> · Tous droits réservés</sub>

</div>
