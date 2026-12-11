# AGENTS.md

Guide de référence pour les agents IA travaillant sur **RAG MCP Studio**.

## Vue d'ensemble du projet

**RAG MCP Studio** est une application autonome en **Java 21** / **Spring Boot 3.4.5** permettant de :
1. Vectoriser localement un dossier de documents dans une base **SQLite portable (`.db`)** avec index plein texte **FTS5**.
2. Exécuter des recherches hybrides (**cosinus vectoriel + FTS5 + Reciprocal Rank Fusion**).
3. Exposer la base via un **serveur MCP (Model Context Protocol)** en **Streamable HTTP** (`2025-03-26`), démarrable/arrêtable à chaud depuis une interface Web autonome.

**Principe non négociable :** 100 % hors-ligne / air-gap, un seul fat-JAR (`target/rag-mcp-studio.jar`), zéro LLM génératif, zéro Ollama, zéro dépendance CDN externe, aucun téléchargement au démarrage. Le moteur d'embedding ONNX quantifié (`e5-small-v2-q`, 384 dimensions) est embarqué dans le JAR via `langchain4j-embeddings-e5-small-v2-q`.

---

## Commandes de build, exécution et tests

Prérequis : **Java 21**, **Maven 3.9+**.

- **Lancer tous les tests** (unitaires + intégration, inclut l'inférence ONNX réelle hors-ligne) :
  ```bash
  mvn test
  ```
- **Lancer une classe de test spécifique** :
  ```bash
  mvn test -Dtest=DynamicMcpServerAdapterTest
  ```
- **Compiler le fat-JAR autonome** (`target/rag-mcp-studio.jar`) :
  ```bash
  mvn clean package
  ```
- **Lancer en mode développement** (UI Web sur `http://localhost:8080`, port MCP par défaut `8081`) :
  ```bash
  mvn spring-boot:run
  ```
- **Exécuter le fat-JAR compilé** :
  ```bash
  java -jar target/rag-mcp-studio.jar
  ```

---

## Architecture hexagonale (Ports & Adapters)

Racine Java : `src/main/java/com/ragmcp/studio/`

- **`domain/model/`** : Modèles métier purs en Java 21 (`record`, `sealed interface` pour `IngestionProgress`). Aucune dépendance Spring ou framework.
- **`domain/port/`** : Interfaces de ports :
  - Sortants : `EmbeddingPort`, `VectorStorePort`, `DocumentExtractorPort`
  - Entrant : `McpServerControllerPort`
- **`domain/service/`** : Logique métier pure :
  - `DocumentChunker` : découpage sensible aux titres Markdown ATX (ignore les blocs de code ` ``` ` / `~~~`), puis paragraphes, phrases et fenêtre glissante avec overlap.
  - `VectorMath` : sérialisation `float[] <-> byte[]` (Little-Endian) et similarité cosinus déroulée par 4.
  - `RrfFusion` : fusion Reciprocal Rank Fusion (`k = 60` par défaut) avec tie-breaking déterministe.
- **`application/`** : Cas d'usage sans annotations Spring :
  - `IngestionService` : exécution asynchrone sur virtual threads (`Executors.newVirtualThreadPerTaskExecutor()`), annulation coopérative, diffusion d'état aux listeners (SSE). Un seul job actif à la fois (`AtomicBoolean`).
  - `SearchService` : vérifie la cohérence des dimensions entre les métadonnées `.db` et le modèle embarqué, puis orchestre vector search + FTS5 + RRF.
- **`adapter/in/mcp/DynamicMcpServerAdapter.java`** : Serveur HTTP embarqué (`com.sun.net.httpserver.HttpServer` + virtual threads) exposant `/mcp` (`POST`, `GET` SSE keep-alive, `DELETE`, `OPTIONS` CORS) en JSON-RPC 2.0. Outils exposés : `search_docs` et `list_indexed_sources`.
- **`adapter/in/web/`** : Contrôleurs Spring MVC (`IngestionController`, `McpAdminController`), DTOs (`adapter/in/web/dto/`), et gestion centralisée des erreurs (`ApiExceptionHandler`).
- **`adapter/out/sqlite/SqliteVectorStoreAdapter.java`** : Gestion SQLite (`metadata`, `chunks`, `chunks_fts` FTS5 + triggers `chunks_ai`/`ad`/`au`), WAL mode en écriture, cache mémoire des vecteurs invalidé par empreinte (`mtime` + taille du `.db` et du `-wal`).
- **`adapter/out/embedding/EmbeddedOnnxEmbeddingAdapter.java`** : Wrapper thread-safe (init lazy) autour de `E5SmallV2QuantizedEmbeddingModel`.
- **`adapter/out/document/FilesystemDocumentExtractor.java`** : Parcours récursif trié. Formats supportés : `.md`, `.txt`, `.pdf` (Apache PDFBox 3), `.java`, `.kt`, `.py`, `.ts`, `.json`, `.yml`. Dossiers ignorés : `.git`, `node_modules`, `target`, `build` et tout dossier commençant par `.`.
- **`config/BeanConfiguration.java`** : Câblage explicite de tous les `@Bean` Spring (y compris `destroyMethod = "close"` sur `IngestionService` et `destroyMethod = "stop"` sur `McpServerControllerPort`).
- **`src/main/resources/static/`** : Frontend vanilla (`index.html`, `styles.css`, `app.js`) sans étape de build JS ni CDN.
- **`src/main/resources/application.properties`** : Port `8080`, `spring.threads.virtual.enabled=true`.

---

## Conventions et règles à respecter

1. **Respect strict des frontières hexagonales** :
   - Ne jamais introduire d'annotations Spring (`@Service`, `@Component`, `@Repository`, etc.) ni d'imports d'infrastructure dans `domain/` ou `application/`.
   - Tout nouveau bean métier ou adapter doit être déclaré explicitement dans `BeanConfiguration`.
2. **Java 21 idiomatique, sans Lombok** :
   - Utiliser des `record`, `sealed interface`, `switch` expressions, `List.copyOf(...)` et `Objects.requireNonNull(...)`.
   - Ne pas ajouter Lombok ni de dépendances superflues au `pom.xml`.
3. **Langues du projet** :
   - Interface Web (`static/`), `README.md` et messages de repli de `ApiExceptionHandler` : **français**.
   - Code, identifiants, exceptions métier, logs d'ingestion et descriptions/réponses des outils MCP : **anglais**.
4. **Zéro dépendance réseau à l'exécution** :
   - Ne jamais ajouter d'appels HTTP sortants, de polices/scripts CDN dans `index.html`, ni de téléchargement de modèles au runtime.

---

## Points d'attention critiques (Gotchas)

- **ClassLoader ONNX en fat-JAR avec Virtual Threads** : Dans `EmbeddedOnnxEmbeddingAdapter.getOrInitModel()`, le `Thread.currentThread().setContextClassLoader(EmbeddedOnnxEmbeddingAdapter.class.getClassLoader())` est **indispensable**. Sans lui, l'initialisation ONNX appelée depuis un virtual thread du `HttpServer` JDK échoue à charger les ressources de `BOOT-INF/lib` dans le fat-JAR Spring Boot. Ne jamais supprimer ce bloc ni son test de non-régression (`EmbeddedOnnxEmbeddingAdapterTest`).
- **Préfixes asymétriques du modèle E5** : Toujours utiliser `embedDocument(...)` (préfixe `"passage: "`) à l'indexation et `embedQuery(...)` (préfixe `"query: "`) à la recherche.
- **SQLite & FTS5** :
  - `initializeDatabase` recrée entièrement le schéma (`DROP TABLE/TRIGGER` + `CREATE`) et évince le cache.
  - Les requêtes utilisateur FTS5 passent par `sanitizeFts5Query(...)` (`"token1" OR "token2"`) pour éviter toute erreur de syntaxe FTS5 sur la ponctuation ou les opérateurs.
  - Les scores `bm25(chunks_fts)` de SQLite sont négatifs (plus négatif = meilleur match) ; l'adapter les inverse en scores positifs.
- **Protocole MCP Streamable HTTP (`DynamicMcpServerAdapter`)** :
  - Les notifications JSON-RPC (sans `id`) doivent retourner `202 Accepted` avec corps vide.
  - `initialize` génère et renvoie l'en-tête `Mcp-Session-Id`.
  - Si `Accept` demande uniquement `text/event-stream` (sans `application/json` ni `*/*`), la réponse `POST /mcp` est encapsulée en événement SSE (`event: message\ndata: ...`).
  - Les erreurs d'exécution d'un outil (ex. paramètre `query` vide ou échec de recherche) retournent une réponse JSON-RPC succès avec `result.isError = true` ; les erreurs protocole (méthode/outil inconnu, JSON invalide) retournent un objet JSON-RPC `error`.

---

## Stratégie de tests

- Framework : **JUnit 5** + **AssertJ** (`assertThat`, `assertThatThrownBy`).
- Les tests n'ont pas besoin de démarrer le contexte Spring (`@SpringBootTest` non utilisé) : instancier directement les services et adapters avec des stubs légers et `@TempDir` pour le système de fichiers / SQLite.
- Pour tester `DynamicMcpServerAdapter`, utiliser le port `0` (port éphémère) et toujours fermer l'adapter dans `@AfterEach`.
- Avant de conclure toute modification :
  - Exécuter `mvn test`.
  - Si la modification touche le packaging, le classloading, `pom.xml` ou `src/main/resources/`, vérifier aussi `mvn clean package`.
