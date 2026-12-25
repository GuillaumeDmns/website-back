# Backend guillaumedamiens.com

API Spring Boot (Java 25) de l'appli de mobilité Île-de-France. Voir `CLAUDE.md` pour l'architecture.

## Développement (tout reste sur ta machine)

Le profil `dev` (par défaut) tape une **base PostgreSQL locale** ; la prod a sa propre base sur le VPS. Rien de la configuration de dev ne part en production : `application-dev.yml` est hors du dépôt et hors du jar.

1. Base locale (une fois) : PostgreSQL 18 + PostGIS installés, puis en superutilisateur (`sudo -u postgres psql`) :
   ```sql
   CREATE ROLE guillaumedamiens LOGIN PASSWORD 'guillaumedamiens';
   CREATE DATABASE guillaumedamiens OWNER guillaumedamiens;
   \c guillaumedamiens
   CREATE EXTENSION IF NOT EXISTS postgis;
   CREATE EXTENSION IF NOT EXISTS pg_trgm;
   CREATE EXTENSION IF NOT EXISTS unaccent;
   ```
2. Configuration : copier `src/main/resources/application-dev-example.yml` en `application-dev.yml` et la remplir. Pour le moment, la dev garde les **mêmes clés PRIM que la prod** : les tests locaux consomment les quotas de la prod. Son secret JWT est le sien, jamais celui de la prod (un jeton signé en dev serait valable en prod) : `openssl rand -base64 48`.
3. Lancer :
   ```bash
   ./mvnw spring-boot:run                 # http://localhost:8080
   ./mvnw clean package -DskipTests       # jar dans target/
   ```
   Au premier démarrage, Liquibase crée les tables ; le GTFS s'importe quelques minutes après (environ 3 min, 3,5 Go), puis à chaque nouvelle publication IDFM.

### Tests

```bash
./mvnw test     # tests unitaires, quelques secondes
./mvnw verify   # + tests d'intégration (environ 20 s), puis le jar
```

Les tests d'intégration démarrent l'application entière contre un PostGIS jetable (Testcontainers) : Docker doit être utilisable par ton utilisateur (`sudo usermod -aG docker $USER`, puis rouvrir la session). Ils n'appellent jamais PRIM ni Google : un faux serveur local répond à leur place, avec un petit réseau GTFS de test. Ils tournent aussi sur GitHub à chaque pull request ; le check « Build and test » doit passer pour fusionner dans `master` (règle de protection de branche, voir plus bas).

L'app de dev (`website-app`) appelle ce backend sur `http://localhost:8080` ; un téléphone Android y accède par `adb reverse tcp:8080 tcp:8080`. Le CORS du profil `dev` n'accepte que `localhost` et `127.0.0.1` ; celui de la prod, seulement `app.guillaumedamiens.com` (le site `guillaumedamiens.com` n'appelle plus l'API). Bruno : environnement `Local`.

### Protéger `master`

Une fois, sur GitHub : *Settings → Rules → Rulesets → New branch ruleset*, cible *Default branch* (`master`), état *Active*, puis cocher :
- *Require a pull request before merging* ;
- *Require status checks to pass* : ajouter le check « Build and test » (il apparaît après un premier passage de la CI) ;
- *Block force pushes*.

## Production

Le VPS (Debian 13) fait tourner :

- le service systemd `guillaumedamiens` (`deploy/guillaumedamiens.service`), sous l'utilisateur système `guillaumedamiens`, avec le jar `/opt/guillaumedamiens/current.jar` (lien vers `releases/`) et le profil Spring `prod` ;
- ses secrets dans `/etc/guillaumedamiens/application-prod.yml` (640, `root:guillaumedamiens`) ; le jar n'en contient aucun ;
- nginx devant l'API (`/api/` sur `guillaumedamiens.com`), le site React et l'app web Flutter (`app.guillaumedamiens.com`).

Logs : `journalctl -u guillaumedamiens -f`. Santé : `curl http://127.0.0.1:8080/api/health`.

### Répertoire de téléchargement du GTFS

Pendant un import, le zip du GTFS est téléchargé dans `application.gtfs.download-dir`, puis supprimé (import réussi ou non). L'import ne démarre pas sous `application.gtfs.min-free-disk-gb` (6 Go) d'espace libre sur le disque de ce répertoire, qui doit donc être celui de la base. Par défaut c'est le répertoire temporaire de la JVM (`/tmp`) ; le profil `prod` le fixe à `/var/lib/guillaumedamiens/gtfs`, le `/tmp` du VPS étant trop petit (« Not enough free disk for a GTFS import »).

L'unité systemd (`ProtectSystem=strict`) ne laisse le service écrire que dans son `/tmp` privé et dans `/var/lib/guillaumedamiens`, son `StateDirectory`, que systemd crée pour l'utilisateur `guillaumedamiens` à chaque démarrage ; l'application y crée `gtfs`. Rien à préparer à la main. Un import qui échoue avec « GTFS download directory … can't be written by the application's user » ou « … can't be created » signale une unité installée sans `StateDirectory`, ou un autre répertoire configuré sans `ReadWritePaths` : les données actuelles restent en place.

Le port SSH du VPS n'est pas écrit dans ce dépôt, qui est public. Dans les commandes de ce README, `<vps>` est un alias de `~/.ssh/config`, qui donne le port à `ssh` comme à `scp` :

```
Host <vps>
    HostName <nom ou IP>
    Port <port>
```

Après une modification de `deploy/guillaumedamiens.service`, l'installer sur le VPS (le déploiement par tag ne livre que le jar) :

```bash
scp deploy/guillaumedamiens.service root@<vps>:/etc/systemd/system/guillaumedamiens.service
ssh root@<vps> 'systemctl daemon-reload && systemctl restart guillaumedamiens && systemctl show guillaumedamiens -p StateDirectory -p ProtectSystem'
ssh root@<vps> df -h /var/lib/guillaumedamiens /var/lib/postgresql   # le même disque, avec au moins 6 Go libres
```

Pour un autre emplacement : `application.gtfs.download-dir` dans `/etc/guillaumedamiens/application-prod.yml` et `ReadWritePaths=` dans l'unité, puis redémarrer le service.

### Déployer

Pousser un tag sur un commit de `master` :

```bash
git tag v1.2.3 && git push origin v1.2.3
```

Le workflow `Deploy` builde le jar et le publie dans la release GitHub du tag ; le VPS le télécharge (un envoi depuis les machines de GitHub vers le VPS plafonne à environ 20 Ko/s, le téléchargement depuis GitHub est rapide) dans `/opt/guillaumedamiens/releases/` avec l'utilisateur `deploy`, vérifie sa somme SHA-256, puis `deploy/activate-release.sh` fait : bascule de `current.jar`, redémarrage, attente de `/api/health` (10 min au plus, `HEALTH_WAIT` en secondes ; abandon plus tôt si le service redémarre en boucle), retour automatique à la version précédente sinon. Les 5 dernières versions restent sur le disque, dont toujours celle d'avant.

Revenir à une version encore présente dans `releases/`, depuis ton poste :

```bash
ssh -i ~/.ssh/guillaumedamiens_deploy deploy@<vps> bash -s -- website-v1.2.2-abc1234.jar < deploy/activate-release.sh
```

Les changesets Liquibase qui ne font qu'ajouter des tables n'empêchent pas ce retour : l'ancien jar ignore les changesets qu'il ne connaît pas et Hibernate ne valide que ses propres tables (vérifié pour `014` à `018`). Les enlever de la base n'est utile que pour les rejouer autrement. Chaque changeset porte son `--rollback` ; à la main, dans une transaction, il faut supprimer ses tables puis sa ligne de `public.databasechangelog`. Exemple pour `014` à `018` :

```sql
BEGIN;
DROP TABLE public.alert_mute, public.setting_change, public.telemetry_daily, public.setting, public.availability_hourly;
DELETE FROM public.databasechangelog
 WHERE author = 'gdamiens' AND id IN ('availability', 'settings', 'telemetry', 'setting-history', 'alert-mute');
COMMIT;
```

Le jar suivant les recrée au démarrage. Avant un déploiement qui migre la base : `pg_dump -n public -Fc guillaumedamiens > avant-vX.Y.Z.dump`.

#### Le verrou de Liquibase

Un démarrage coupé au milieu d'une migration laisse le verrou posé : les démarrages suivants l'attendent 5 min puis échouent (`Could not acquire change log lock`), quelle que soit la version. Pour le lever, sur le VPS :

```bash
systemctl stop guillaumedamiens                       # d'abord : rien ne doit être en train de migrer
sudo -u postgres psql guillaumedamiens -c 'SELECT * FROM public.databasechangeloglock'
sudo -u postgres psql guillaumedamiens -c 'UPDATE public.databasechangeloglock SET locked = false, lockgranted = NULL, lockedby = NULL'
systemctl start guillaumedamiens
```

Pour l'éviter : mesurer un changeset sur les grosses tables de `gtfs` (12 millions de lignes pour `stop_times`) sur la base de dev avant de le livrer, et s'il peut dépasser 10 min, activer la version à la main avec plus de temps :

```bash
ssh -i ~/.ssh/guillaumedamiens_deploy deploy@<vps> HEALTH_WAIT=3600 bash -s -- <jar> < deploy/activate-release.sh
```

Secrets GitHub du dépôt (ou de l'environnement `production`) :

| Secret | Valeur |
|---|---|
| `DEPLOY_HOST` | nom ou IP du VPS |
| `DEPLOY_PORT` | port SSH du VPS (jamais écrit dans le dépôt, qui est public) |
| `DEPLOY_SSH_KEY` | clé privée de l'utilisateur `deploy` |
| `DEPLOY_KNOWN_HOSTS` | sortie de `ssh-keyscan -p <port> <hôte>` |

### Migration initiale du serveur (une seule fois)

**Faite le 9 octobre 2026.** Le VPS est un conteneur LXC (ZAP-Hosting) : les directives systemd qui créent des namespaces (`PrivateTmp`, `ProtectSystem`…) y faisaient échouer le service, l'unité ne les avait plus ; elle les a de nouveau depuis le passage à un VPS KVM (12 novembre 2026). Avec `ProtectSystem=strict`, l'application n'écrit que dans son `/tmp` privé et dans `/var/lib/guillaumedamiens`. La configuration de prod vient de l'`application-dev.yml` du jar de mars (`/root/target/website-0.0.1-SNAPSHOT.jar.old`), le seul à contenir encore les secrets, plus le client Google.

Avant : le service tournait en `root` depuis `/root/target`, sans profil, avec les secrets embarqués dans le jar. Ne plus déployer de jar buildé depuis ce code avant cette migration : il ne contient plus `application-dev.yml`.

1. En local, builder le jar et créer la clé de déploiement :
   ```bash
   ./mvnw clean package -DskipTests
   ssh-keygen -t ed25519 -N "" -C github-actions-deploy -f ~/.ssh/guillaumedamiens_deploy
   ssh root@<vps> mkdir -p /root/migration
   scp -r deploy target/website-0.0.1-SNAPSHOT.jar ~/.ssh/guillaumedamiens_deploy.pub root@<vps>:/root/migration/
   ```
2. Sur le VPS, en `root` :
   ```bash
   cd /root/migration
   bash deploy/migrate-server.sh website-0.0.1-SNAPSHOT.jar guillaumedamiens_deploy.pub
   ```
   Le script crée les utilisateurs `guillaumedamiens` et `deploy`, copie la configuration du jar actuel dans `/etc/guillaumedamiens/application-prod.yml` (il en affiche les clés, valeurs masquées : vérifier qu'il n'y reste rien de propre au poste de dev), installe le jar et l'unité, donne à `deploy` le seul droit de redémarrer le service, puis redémarre. Si le service ne répond pas, l'ancienne unité est remise.
3. Toujours sur le VPS, appliquer la configuration nginx :
   ```bash
   bash deploy/nginx/apply.sh
   ```
   Compression, logs de l'API sans les paramètres (positions), limite de débit par IP, en-têtes de sécurité, réponse JSON pendant les redémarrages. Le bloc `location /api` du site `guillaumedamiens.com` est remplacé par le snippet ; tout est remis si `nginx -t` échoue (copies dans `/root/nginx-backup-*`).
4. Vérifier que `deploy` peut se connecter (si `sshd_config` restreint les utilisateurs avec `AllowUsers`, l'y ajouter), puis renseigner les secrets GitHub :
   ```bash
   ssh -i ~/.ssh/guillaumedamiens_deploy deploy@<vps> true
   ssh-keyscan -p <port> <hôte>   # → DEPLOY_KNOWN_HOSTS
   ```
5. Après quelques jours sans souci : supprimer `/root/target` (anciens jars avec les secrets, logs depuis 2025) et la copie de l'ancienne unité. Changer alors le secret JWT dans `/etc/guillaumedamiens/application-prod.yml` (tout le monde est déconnecté) et, si possible, les clés PRIM.

### Connexion avec Google

Dans `/etc/guillaumedamiens/application-prod.yml`, sous `application:` :

```yaml
  google:
    client-ids:                 # clients OAuth dont les ID tokens sont acceptés (web, iOS, desktop)
      - 1234-web.apps.googleusercontent.com
  admin-emails:                 # emails Google vérifiés qui reçoivent ROLE_ADMIN à la connexion
      - ton.adresse@gmail.com
```

Sans client id, `POST /api/auth/google` répond 503. Les apps Android, iOS et web obtiennent elles-mêmes leur ID token : elles n'ont besoin d'aucun secret Google sur le serveur.

Les apps **Linux et Windows** n'ont pas de SDK Google : elles se connectent par le navigateur du système, et c'est le serveur qui termine l'échange avec Google (`POST /api/auth/google/desktop`, détail dans `CLAUDE.md`). Il lui faut le secret du client web :

1. Dans la console Google Cloud (API et services → Identifiants → le client OAuth de type « Application Web »), ajouter aux **URI de redirection autorisés** `https://guillaumedamiens.com/api/auth/google/desktop/callback` (et `http://localhost:8080/api/auth/google/desktop/callback` pour le développement), puis copier le **code secret du client**.
2. Sous `application: google:` de `/etc/guillaumedamiens/application-prod.yml` (et de l'`application-dev.yml` local) :

```yaml
    desktop:
      client-id: 1234-web.apps.googleusercontent.com
      client-secret: GOCSPX-…        # secret : jamais dans le dépôt
```

Sans secret, `POST /api/auth/google/desktop` répond 503 et l'app desktop continue sans compte.

La connexion se fait **uniquement avec Google** : il n'y a plus de comptes à mot de passe. Pour Bruno et les scripts, un admin crée un **jeton d'API personnel** (`gdpat_…`, 365 jours au plus) dans « Mon compte » de l'app, puis le met dans la variable secrète `apiToken` de l'environnement Bruno : la collection l'échange toute seule contre un JWT (`POST /api/auth/api-token`). On le révoque au même endroit.

### Alertes sur le téléphone (ntfy)

Le serveur vérifie chaque minute ce qui mérite un coup d'œil (GTFS en retard, PRIM coupé, quota presque épuisé, site ou certificat, disque, sécurité, tâche en échec, erreurs) et l'affiche dans l'administration. Pour le recevoir aussi sur le téléphone :

1. Installer l'app **ntfy** et s'abonner à un sujet au nom impossible à deviner (par exemple `gd-admin-` suivi de 20 caractères aléatoires : sur ntfy.sh, qui connaît le nom lit les messages).
2. Sous `application:` de `/etc/guillaumedamiens/application-prod.yml`, puis redémarrer le service :

```yaml
  alerts:
    ntfy-url: https://ntfy.sh/gd-admin-xxxxxxxxxxxxxxxxxxxx
    # ntfy-token: tk_…           # seulement pour un sujet protégé par un jeton
```

3. Dans l'administration, « Réglages & accès » → « Envoyer une notification de test ».

Chaque matin à 8 h, un résumé discret de la veille arrive aussi sur ce sujet (utilisateurs, appels PRIM, erreurs du serveur et de l'app, alertes) ; `daily-summary: false` sous `alerts:` le coupe. Une alerte en cours peut être mise en sourdine depuis l'administration.

Une alerte part quand elle est vue deux minutes de suite, puis « Résolu » quand elle a disparu deux minutes de suite. Un tap sur la notification ouvre l'administration. Les textes ne contiennent ni compte ni adresse.

### Réglages à chaud

Les versions minimales des apps, les fonctions coupées, le message pour tous, la part des invités dans les quotas, les budgets d'itinéraires et les limites de requêtes se changent dans l'administration (« Réglages & accès »), sans redémarrage : gardés dans la table `setting`, ils remplacent les valeurs de la configuration, qui restent les valeurs par défaut (« Revenir à la configuration »).

### App web

En ligne depuis le 9 octobre 2026 sur `https://app.guillaumedamiens.com` : site nginx activé (`/etc/nginx/sites-enabled/app.guillaumedamiens.com`), certificat Let's Encrypt posé par certbot (renouvelé par `certbot.timer`). Les builds arrivent par la CI de website-app (tag `v*`) dans `/var/www/guillaumedamiens-app/releases/<version>/`, avec un lien `current`. `deploy/nginx/apply.sh` n'installe ce site que la première fois : certbot y a ajouté son bloc HTTPS, qu'il ne faut pas écraser.

## Licence

Voir [LICENSE.md](LICENSE.md)
