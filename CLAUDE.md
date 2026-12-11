# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

---

# OpenFilz Core — Architecture Guide

## Project Overview

OpenFilz is an Open Source Document Management System (DMS) built with Spring Boot 4, Spring WebFlux (reactive), and R2DBC.

**Version:** 1.2.18-SNAPSHOT
**License:** AGPL-3.0

**Key Components:**
- `openfilz-api` — Core DMS service (REST + GraphQL)
- `openfilz-sdk` — Multi-language SDKs (Java, Java Reactive, Python, TypeScript, C#)

**Tech Stack:**
Java 25, Spring Boot 4+ (Spring Framework 7, Jackson 3), WebFlux, R2DBC, PostgreSQL, MinIO/S3, OAuth2/JWT, OpenSearch

---

## 1. Package Structure

### openfilz-api
```
org/openfilz/dms/
├── config/             Spring configurations
├── controller/         HTTP handlers (REST + GraphQL)
├── service/            Business logic interfaces + impl
├── repository/         R2DBC repositories + custom DAOs
├── entity/             R2DBC entity models
├── dto/                Request/Response DTOs
├── enums/              Role, DocumentType, AuditAction
├── exception/          Custom exceptions
├── mapper/             MapStruct mappers
└── utils/              Helpers (JwtTokenParser, etc.)
```

**Patterns:**
- Strategy: Storage abstraction (local vs MinIO)
- Template Method: AbstractSecurityService
- DAO: DocumentDAO for complex queries

**Extensibility convention (open-core boundary):** the core provides `protected`, overridable **hooks** (Template Method) with safe defaults so downstream/extension layers can vary behaviour without core knowing about them. Do **not** bake variant-specific logic, fields, imports, or wording into core base classes — keep base classes free of concepts the core doesn't ship. When an external layer needs to influence core behaviour, add the minimal overridable seam to the base class and implement the real logic in the subclass (e.g. `AbstractOnlyOfficeService.isDocumentReadOnly(Document)` returns `false` by default and is consulted in `buildEditorConfig`). The only acceptable change to a core base class is the seam needed to enable the override.

---

## 2. Storage Abstraction

### StorageService Interface
All methods return Mono (reactive):
- `Mono<String> saveFile(FilePart)` — store new file
- `Mono<String> replaceFile(oldStoragePath, FilePart)` — replace file content
- `Mono<Resource> loadFile(storagePath)` — retrieve file
- `Mono<Void> deleteFile(storagePath)` — remove file
- `Mono<String> copyFile(sourceStoragePath)` — duplicate file
- `Mono<Long> getFileLength(storagePath)` — get file size

### Implementations
**FileSystemStorageService:**
- Activated: `storage.type=local`
- Java NIO Files API
- Path: `{UUID}#{filename}`

**MinioStorageService:**
- Activated: `storage.type=minio`
- Piped streams for uploads (shared `uploadToObject()` method used by both `saveFile` and `replaceFile`)
- WORM mode support
- Bucket versioning support: when `versioning-enabled=true`, `replaceFile` overwrites the same object (MinIO keeps previous versions automatically) and returns the unchanged storage path
- I/O on `boundedElastic()`

### MinioProperties (`@ConfigurationProperties(prefix = "storage.minio")`)
Centralized MinIO configuration used by `MinioStorageService` and `MinioChecksumService`. Also used by `MinioThumbnailStorageService` for endpoint/credentials (but thumbnails always use their own bucket):
- `endpoint` — MinIO server URL
- `accessKey` — MinIO access key
- `secretKey` — MinIO secret key
- `bucketName` — bucket name for document storage
- `versioningEnabled` — enables S3 bucket versioning (default: `false`)

### Configuration
```yaml
storage:
  type: local
  local.base-path: /tmp/dms-storage
  minio:
    endpoint: http://localhost:9000
    access-key: minioadmin
    secret-key: minioadmin
    bucket-name: dms-bucket
    versioning-enabled: false
```

### Thumbnail Storage
Thumbnails use a **separate** storage location from documents, controlled by `openfilz.thumbnail.storage.*`:

- **`use-main-storage=true`** (default): storage **type** follows `storage.type`, but paths/buckets come from thumbnail config
- **`use-main-storage=false`**: storage **type** follows `openfilz.thumbnail.storage.type`

In both modes:
- **Local**: path from `openfilz.thumbnail.storage.local.base-path` (fallback: `storage.local.base-path`), with `/thumbnails` subdirectory
- **MinIO**: bucket from `openfilz.thumbnail.storage.minio.bucket-name` (default: `dms-thumbnails`), endpoint/credentials from main MinIO config

**Implementations:** `FileSystemThumbnailStorageService` (local), `MinioThumbnailStorageService` (minio) — activated via `@ConditionalOnExpression`

---

## 3. TUS Protocol (Resumable Uploads)

TUS enables resumable, chunked file uploads — critical for large files or unreliable connections.

### Components
- **TusController** (`/api/v1/tus`) — Full TUS 1.0.0 protocol (OPTIONS, POST, HEAD, PATCH, DELETE, finalize)
- **TusUploadService / TusUploadServiceImpl** — Manages chunked uploads with expiration
- **TusUploadCleanupScheduler** — Background cleanup of expired uploads
- **TusProperties** — Configuration (max upload size, chunk size, expiration)

### Storage
TUS uploads use a `_tus/` prefix in both filesystem and MinIO storage. After all chunks are received, the file is finalized and moved to the standard storage path.

### Configuration
```yaml
openfilz:
  tus:
    enabled: true
```

---

## 4. Security & Authorization

### OAuth2/JWT Flow
Bearer token → ReactiveJwtDecoder → SecurityService.authorize()

### SecurityService
**AbstractSecurityService:**
- Extracts roles from JWT claims
- HTTP method to role:
  - DELETE → CLEANER
  - GET/search → READER, CONTRIBUTOR
  - POST/PUT → CONTRIBUTOR
  - /audit → AUDITOR
  - e-Sign writes → CONTRIBUTOR (+ SIGN_REQUESTER when `openfilz.signature.require-requester-role=true`)

**SecurityServiceImpl:** Default (full CRUD)

**WORM is a rule, not an implementation.** `WormPolicy` (default `DefaultWormPolicy`, driven by
`openfilz.security.worm-mode`) says whether a request falls inside a write-once perimeter;
`AbstractSecurityService` owns what that forbids (`isWormForbidden` / `isWormCreation`) and applies
it **before** any role or edition-specific rule, so every implementation inherits it — including
the enterprise one, whose `isCustomAccessAuthorized` would otherwise authorise its own writes
straight past it. Reads, the POST-shaped searches and the creation whitelist (upload, new folder,
copies, `/pdf`) pass; everything else is refused.

The mode used to be a rival bean (`WormSecurityServiceImpl`) that refused to start under
`openfilz.features.custom-access=true` — i.e. on every Enterprise deployment — while the product
advertised it. That bean and `DefaultRolesNoWormCondition` are gone. `DefaultWormPolicy` keeps the
start-up guards (`no-auth` and `calculate-checksum` must be compatible); `custom-access` is no
longer among them. The same perimeter is re-applied in `DefaultAiToolRolePolicy`, because AI-chat
and MCP tool calls never reach the HTTP security chain.

### Configuration
```yaml
spring.security.oauth2.resourceserver.jwt:
  jwk-set-uri: http://localhost:8080/realms/.../protocol/openid-connect/certs

openfilz.security:
  no-auth: false
  worm-mode: false
  role-token-lookup: REALM_ACCESS   # OPENFILZ_SECURITY_ROLE_TOKEN_LOOKUP: REALM_ACCESS | GROUPS
  root-group: OPENFILZ             # OPENFILZ_SECURITY_ROOT_GROUP (GROUPS mode only)
```

**Role lookup modes.** `REALM_ACCESS` reads `realm_access.roles`; `GROUPS` reads the `groups` claim
and grants a role only for the exact path `/<root-group>/<ROLE>` (`/OTHER/ADMIN` grants nothing —
`RoleTokenLookupAuthorizationTest`). `AutorizationMode` owns the mode: `groupPath(role)` and
`roleClaims(roles)` — every **synthetic** JWT the server builds must take its role claims from
`roleClaims(...)` (or carry none in either claim), never a hand-written `realm_access` alone, or it
is role-less in GROUPS mode.

---

## 5. Reactive Patterns

### Types
- `Mono<T>`: Single async value
- `Flux<T>`: Stream of async values

### Key Patterns
1. `flatMap`/`flatMapSequential` composition
2. `subscribeOn(boundedElastic())` for blocking I/O
3. Piped streams for large uploads
4. `@Transactional` for R2DBC

---

## 6. Database Layer (R2DBC)

### Entity (Document)
- `@Table("documents")`
- Fields: id, name, type, parentId, storagePath, metadata (JSONB)
- Hierarchical: parentId NULL = root

### Repositories
**DocumentRepository:** Spring Data R2DBC CRUD
**DocumentDAO:** Custom complex queries (recursive CTEs)

### Migrations
Flyway with JDBC for schema migrations: `src/main/resources/db/migration/V{version}__{description}.sql`.
**A new migration is named with a UTC timestamp inside the `V1` major: `V1_<yyyyMMddHHmm>__<description>.sql`**
(e.g. `V1_202612011530__x.sql`; existing `V1_<n>` files stay), so branches developed in parallel never pick the
same number. It must also sort above the newest migration on the base branch's tip when it is merged (rename it
with the current time otherwise): a product that embeds this API next to migrations of its own may run Flyway
without `out-of-order`, and a lower version then stops it from starting. Never edit a released migration.

---

## 7. GraphQL

### Configuration
```java
@Bean RuntimeWiringConfigurer runtimeWiringConfigurer();
// Registers: Json, UUID, DateTime scalars
```

### Schema (document.graphqls)
```graphql
type Query {
  listFolder(request: ListFolderRequest!): [FolderElementInfo]
  documentById(id: UUID!): DocumentInfo
  count(request: ListFolderRequest): Long
}
```

### Resolvers (DocumentQueryController)
- `@QueryMapping documentById()`
- `@QueryMapping listFolder()`

---

## 8. Key Services

### DocumentService
- createFolder, uploadDocument, downloadDocument
- moveFolders, copyFolders, renameFolder, deleteFolders
- moveFiles, copyFiles, renameFile, deleteFiles
- updateMetadata, deleteMetadata
- searchDocumentsByMetadata

### DocumentServiceImpl
- Reactive composition, hierarchical structure
- Duplicate name prevention, JSONB metadata
- Audit trail, ZIP downloads

### AuditService
Events: UPLOAD, DELETE, MOVE, COPY, RENAME, CREATE_FOLDER, etc.
Optional audit chain verification (hash chain for integrity): `openfilz.audit.chain.enabled`

### Integrity ledger and campaigns
- **Ledger** (`document_integrity`, V1_13, `DocumentIntegrityService`): append-only (database trigger), one row per
  content change (upload, TUS finalize, replace, version restore), written only when `openfilz.calculate-checksum` is on.
  Copies and e-Sign outputs are new documents with no entry.
- **Campaigns** (`service/integrity/`, `V1_202612071800`, admin guide "Integrity campaigns"): `IntegrityVerificationService.verify`
  reads the newest ledger entry, hashes the object **through `StorageService.loadFile`** (the door a download uses, so any
  storage decorator is in the path; never the `ChecksumService` beans, which exist only when checksums are on) and
  answers `MATCH` / `MISMATCH` / `UNREADABLE` / `NOT_LEDGERED`. `NOT_LEDGERED` is neither a success nor a failure, is
  never read from storage and has its own counter: do not fold it into either side. `IntegrityCampaignServiceImpl` runs
  FULL / SAMPLE / FOLDER campaigns: batches by keyset (`IntegrityCampaignStore`), small concurrency, a pause between
  batches, one short transaction per check; never-verified files first, then oldest verification first, only files
  last verified before the campaign started. So `integrity_verification` IS the cursor: a PARTIAL campaign is continued
  by the next, and a campaign left RUNNING by a stopped instance is taken over (stale heartbeat, `resumeInterrupted`)
  with nothing to replay. One RUNNING campaign per deployment = partial unique index, not an in-memory flag.
  `integrity_finding` is append-only (trigger). `N` unreadable in a row = FAILED (storage down), not N findings.
- **Runtime switch** `openfilz.integrity.campaign.active` (text: empty = off, except under WORM = on); no bean condition
  anywhere, `IntegrityCampaignScheduler` asks per tick. Seam `IntegrityAlertListener` (default
  `LoggingIntegrityAlertListener`, ERROR lines): `onIncident` / `onCampaignCompleted` / `onCampaignFailed`, called after
  the finding is stored, failures swallowed. One `AuditAction.INTEGRITY_CAMPAIGN` entry (`IntegrityCampaignAudit`) per
  finished campaign. REST `IntegrityCampaignController` under `/audit/integrity/**` = AUDITOR for every method
  (`isAudit`), exempt from the WORM prohibition (`isIntegrityCampaign`); it carries no `custom-access` condition, unlike
  `AuditController`. Tests: `IntegrityVerificationServiceImplTest`, `IntegrityCampaignServiceImplTest` (in-memory store),
  `e2e/IntegrityCampaignIT` (alters / deletes the stored object on disk, FOLDER campaigns only: the test database is shared).

### Soft Delete / Recycle Bin
- **DocumentSoftDeleteService** — marks files as deleted (keeps physical files)
- **RecycleBinController** (`/api/v1/recycle-bin`) — list, restore, permanently delete, empty
- **RecycleBinCleanupScheduler** — auto-cleanup of old deleted items
- Requires: `openfilz.soft-delete.active=true`

### Checksum Calculation
- **ChecksumService** — SHA-256 checksum per file on upload
- Implementations: `FileSystemChecksumService`, `MinioChecksumService` (with versioning support)
- **ChecksumSaveDocumentServiceImpl** — decorator that calculates checksum during save
- Configuration: `openfilz.calculate-checksum: false` (default)

### Quota Management
- **QuotaProperties** — deployment defaults, read per call (runtime changes apply at once):
  `openfilz.quota.file-upload` (MB per file → 413 `FileSizeExceeded`), `openfilz.quota.user` (default MB per
  user → 507 `UserQuotaExceeded`), `openfilz.quota.total` (MB for the whole instance → 507 `InstanceQuotaExceeded`); 0 = no limit.
- **`service/quota/StorageQuotaService`** (`DefaultStorageQuotaService`) is the ONLY place quotas are resolved and
  enforced — upload, multi-upload, TUS create/finalize, replace (growth only), unzip (once per archive), recycle-bin
  restore, copy (files: once per request; folders: once per folder, every file below it summed by `DocumentDAO.getFolderFilesSize`; a folder copy takes active children only, never the recycle bin) all call `checkFileSize` / `checkStorage` / `checkUpload`. Never re-implement a quota check in a service.
- Effective user limit, most specific wins: own override (`user_storage_quota`, V1_15; 0 = exempt) > inherited
  (`inheritedQuotas` hook — none in core, EE = teams) > default. Seams (protected): `usedBytes` (core = `created_by`),
  `inheritedQuotas`, `chargedUsers`, `displayName`.
- REST: `GET /api/v1/quotas/me` (any user); `/api/v1/admin/quotas[/users[/{username}]]` (GET/PUT/DELETE, `Role.ADMIN`
  via the `AbstractSecurityService.isQuotaAdminAuthorized` hook; outside the WORM perimeter). Error bodies carry
  `ErrorResponse.error` (the `OpenFilzException` code). TUS create/PATCH refusals carry the same JSON body; a PATCH past
  the declared `Upload-Length` is 413 (`TusUploadLengthExceededException`).
- Dashboard: `StorageBreakdown.quota` = the caller's `MyStorageQuota` (the ring); `totalStorageAvailable` is the limit
  matching `totalStorageUsed` (`StatisticsDAO.isScopedToCaller()`: instance limit in core, the caller's in EE).
- Tests: `DefaultStorageQuotaServiceTest`, `e2e/StorageQuotaAdminIT` (Keycloak, `admin-user` has `ADMIN` in the test
  realm), `e2e/InstanceQuotaIT` (instance limit + TUS bodies), plus the older `QuotaIT` / `FileQuotaIT`.

### Favorites
- **FavoriteController** (`/api/v1/favorites/{documentId}`) — add, remove, toggle, check
- **FavoriteService / FavoriteServiceImpl** — user-specific favorites
- **UserFavorite entity** — user + document association

### Thumbnail Generation
- **ThumbnailController** (`/api/v1/thumbnails/img/{documentId}`) — serve thumbnails
- **ThumbnailService / ThumbnailServiceImpl** — generate via Gotenberg and PDFBox
- **ThumbnailPostProcessor** — triggers generation after uploads
- Configuration: `openfilz.thumbnail.active`, `openfilz.thumbnail.gotenberg-url`

### OnlyOffice Integration
- **OnlyOfficeController** (`/api/v1/onlyoffice`)
  - `GET /config/{documentId}` — editor config with JWT
  - `POST /callback/{documentId}` — document save callbacks
  - `GET /status` — check if enabled
  - `GET /supported` — check file type support
  - `GET|POST /language/{documentId}` — proofing language of a Word document: declared (`w:lang`) vs detected
    from its text (`service/language/`: `DocxLanguage` reads/writes `styles.xml` docDefaults + the Normal style + runs
    as text — the Normal style because OnlyOffice's save drops an `en-US` docDefaults language (its built-in default)
    but keeps a style's; a part is read in linear time whatever it holds: tags match `[^<>]*`, elements go through
    `first()`, never a `<x>(.*?)</x>` pattern (`aPartOfUnclosedTagsIsReadInLinearTime`),
    `TextLanguageDetector` = function words, no model), set = new version through `replaceDocumentContent`
  - `GET /config/{id}?lang=` — editor UI language (hidden param, `DocumentLanguages.uiLanguage`, default `en`)
- **OnlyOfficeJwtService** — JWT token generation for OnlyOffice
- **A save never overwrites what it did not start from.** Opening an editor records the session (`onlyoffice_editor_session`, V1_20, `EditorSessionStore`): its key and a marker of the content it starts from, the latest version id, or the storage path where versioning is off. Never `updated_at`: a rename, a move or a metadata change moves it. The save callback downloads first, then compares: same marker = replace and move the base (force save then close is no conflict); different = the current content stays and the work goes to `<name> (editor copy <date>).<ext>` next to it, audit `ONLYOFFICE_SAVE_CONFLICT`, `EditorConflictNotifier` seam (no-op in core); later saves of that session update that copy. No row (older session) = saved with a warning. A refused copy (WORM, rights, size or quota, antivirus: `isFinalRefusal` names them one by one) is audited, then answers `error: 1` through `ConflictCopyRefusedException` (the refusal itself would answer 403, which the callback keeps for a callback that is not the document server's). Never "saved": the document server holds the only copy of that work, and on an error it keeps the file (its forgotten files) and a force save shows the failure in the editor. One audit entry per refused save. Any other failure, a storage, index or audit one included, also answers `error: 1`, unaudited. A write landing between the comparison and the replacement can still be overwritten: the window is short, not closed. `EditorSessionCleanupScheduler` removes closed rows after a day, silent ones after a week. Tests: `OnlyOfficeEditorConflictIT` (local) + `OnlyOfficeEditorConflictVersionedIT` (MinIO), `AbstractOnlyOfficeServiceConflictCopyTest`.
- Configuration: `onlyoffice.enabled`, `onlyoffice.document-server.url`, `onlyoffice.jwt.secret`

### e-Sign (electronic signatures)
See `docs/esign.md`. Envelope engine in core (`SignatureService`/`SignatureTemplateService`/`SignaturePdfService`, controllers `SignatureController`/`SignatureTemplateController`/`PublicSignatureController`, Flyway `V1_7`). Runtime toggle `openfilz.signature.active` (controllers answer 404 when off, `SignaturePublicSecurityConfig` uses the sentinel-path trick, surfaced as `Settings.signatureActive`). Edition seams live in `service/signature/` (`SignatureAccessPolicy`, `SignatureActorResolver`, `SignatureNotifier`, `SignatureMailer`, `SignatureSealer`, `SignatureOtpSender`, `SignatureCompletionListener`) with permissive/no-op core defaults — EE overrides them `@Primary`; `AbstractSecurityService.isSignatureAuthorized` is the role hook (writes need CONTRIBUTOR, plus the `SIGN_REQUESTER` role when the runtime toggle `openfilz.signature.require-requester-role` is on — surfaced as `Settings.signatureRequesterRoleRequired`). Sealers (`InProcessSignatureSealer` self-signed/pkcs12, `CloudSignatureSealer` hash-only to sign.openfilz.com) are plain classes chosen at runtime in `SignatureConfig` so exactly one core `SignatureSealer` bean exists (EE injects it as fallback via `@Qualifier(SignatureConfig.CORE_SEALER)`). `spring-boot-starter-mail` + Bouncy Castle were added for it; mails are localised from `signature-mail/messages_*.properties`. ITs under `e2e/signature` capture signing links through a `@Primary` test `SignatureMailer`; they also run inside the EE build, so they use `admin-user` (has the EE `EDIT_SHARE` role) as initiator.

### PDF tools (merge / split / rotate / organize pages)
See `docs/pdf-tools.md`. One PDFBox primitive — `service/pdf/PdfCompositionEngine` (a *page composition*:
the output is exactly the listed `(source, page, rotation)` refs; split = N compositions; temp-file stream
cache, sources kept open until save) — orchestrated by `PdfToolsServiceImpl`: sources read via
`findDocumentToDownloadById` (`AccessType.RO`), limits from `PdfToolsProperties` (`openfilz.pdf-tools.*`,
semaphore-bounded on `boundedElastic`), write-back **only** through `uploadDocument` / `replaceDocumentContent`
(`PathFilePart`) so audit/versioning/checksum/quota/thumbnails/indexing apply, plus an `AuditAction.PDF_TRANSFORM`
entry (`PdfTransformAudit`: operation, source ids) on every output; top-level bookmarks are re-pointed at the
surviving pages. Guards: `PdfToolsException` (422 not-a-PDF / encrypted / too many pages or outputs; 409
signed-without-acknowledgement / active e-Sign envelope / WORM in-place; 503 busy). REST `PdfToolsController` at
`/api/v1/pdf` (`info`, `merge`, `split`, `organize`, `rotate`) — runtime toggle `openfilz.pdf-tools.active`
(**default on**, 404 when off, `Settings.pdfToolsActive`; no `@Valid` on the bodies so the 404 wins over
validation — the service validates and answers 400); `AbstractSecurityService` allow-lists `/pdf/**` (GET →
READER/CONTRIBUTOR, POST → CONTRIBUTOR; WORM keeps POST but the service refuses `NEW_VERSION`). Page selection
grammar in `PageRangeParser` (`1-3,7,10-`, odd/even/all). AI/MCP: `PdfAiTools` (7 `@Tool`s, self-enforcing
`AiToolRolePolicy` + `AiAccessPolicy`) registered by `PdfAiToolsContributor` (+ `PdfAiToolsRuntimeHints` for
native) — `McpToolContributor.exposeInChat()` is the opt-in that also binds a contributor's tools into the chat
assistant (`ChatClientAssembler.assemble(model, docTools, extraTools)`); only contributors whose tools gate roles
themselves may opt in. Tests: `PdfCompositionEngineTest`, `PageRangeParserTest`, `PdfToolsServiceImplTest`
(guards/naming/provenance with mocks), `e2e/pdf/PdfToolsIT` (Keycloak roles, all flows, PDFs generated by
`PdfTestFiles`), `e2e/pdf/PdfAiToolsIT` (the same engine through the 7 `@Tool` methods over MCP: name/folder
resolution, the split-mode and page-selection vocabulary, in-place vs. new-document routing, READER refused),
`PdfToolsDisabledIT`; the MCP suites include the PDF tools in their advertised-set assertions
(`McpProtocolIT.argumentsFor`).

### ZIP extraction (unzip)
`POST /api/v1/files/{fileId}/unzip` (`FileController` → `UnzipServiceImpl`, body `UnzipRequest`
{`targetFolderId`, `targetRoot`, `newFolderName`, `allowDuplicateFileNames`} — none = the ZIP's own folder;
`UnzipResponse` counts + per-entry `skipped` with a `SkipReason`). Built for throughput: the ZIP is read once
(`Resource.isFile()` → opened in place, else one temp copy), `ZipExtractionPlan` plans everything from the central
directory (normalised paths, zip-slip / drive-letter / control-char refusal, implicit folders, `__MACOSX` and
`.DS_Store` ignored, `openfilz.unzip.*` limits → `UnzipException` 413/422) and the user quota is checked **once**;
folders are created level by level through `DocumentService.createFolder` (existing ones merged), files are inflated
`parallelism` at a time straight from `ZipFile` random access through `SaveDocumentService.doSaveFile` with an
`InputStreamFilePart` (sized; `MinioStorageService.saveFile` turns it into one `PutObject` of known length, no pipe),
guarded by `SizeLimitedInputStream` against lying central directories. Name clashes are resolved against one listing per
pre-existing folder. Audit = one `UPLOAD_DOCUMENT` per file + `CREATE_FOLDER` per folder (EE webhooks / desktop sync feed
see them; no new `AuditAction`). Security: `/files/**` POST = CONTRIBUTOR; `isWormCreation` admits it (`isUnzip`).
Tests: `ZipExtractionPlanTest`, `e2e/UnzipIT` (local) + `UnzipMinioIT`.
**Bounded post-processing.** Each saved file's heavy background work — Tika text extraction + indexing, thumbnails,
embeddings — goes through the shared `BoundedTaskQueue` bean `postProcessingQueue` (`PostProcessingConfig`,
`openfilz.post-processing.concurrency`, 0 = CPUs, min 2; FIFO, unbounded in memory). Before it, an unzip of ~150 files
started all of it at once and starved the API (and could OOM it). New fire-and-forget heavy work after a save should
`postProcessingQueue.run(...)` too; a task must never wait on another task of the same queue (deadlock).

### Workflows (statuses / transitions / tasks)
See `docs/workflows.md`. A native state machine per document, no external engine. Definition = JSON
`WorkflowSpec` (`dto/workflow/*`: states with `kind` START/STEP/END, `assignees` INITIATOR/USERS/ROLE/
CHOSEN_AT_START, `dueInDays`, `transitions` (buttons, optional `requireComment`), `onEnter` actions
MOVE_TO_FOLDER/SET_METADATA/NOTIFY) validated by the pure `WorkflowSpecValidator` (mirrored in the web
designer, problems carry a JSON-pointer-like `path`). Flyway `V1_11`: `workflow_definition`,
`workflow_instance` (spec **snapshotted** at start, partial unique index = one RUNNING instance per
document), `workflow_task` + `workflow_task_candidate` (e-mail candidates; `candidate_role` for ROLE
tasks), `workflow_event` (timeline). Engine `WorkflowServiceImpl`: every mutation is one transaction,
notifications / mails / on-enter actions are queued in a `SideEffects` bag and run **after the commit
under the actor's Authentication** (audit names the real person; a failed action is an `ACTION_FAILED`
event, never a failed transition). Task completion is a conditional `UPDATE … WHERE status='OPEN'`
(two racing candidates → 409). **Parallel review** (`WorkflowState.review` = `WorkflowReview {rule ALL|FIRST_REJECTION|QUORUM,
quorum, approveTransition}`, STEP with USERS/CHOSEN_AT_START only): one task per reviewer sharing `workflow_task.review_group`
(`V1_14`), each vote = a `REVIEWED` event + `WORKFLOW_REVIEWED` audit, the pure
`WorkflowReviewDecider` turns the round's votes into one transition (remaining reviews → CANCELLED); `complete` locks the
instance row (`SELECT … FOR UPDATE`) first so concurrent votes serialise; tasks carry `review` progress
(`WorkflowReviewProgressDTO`). Hot folders: `WorkflowTriggerService.afterUpload` is called by
`DocumentController` / `TusController` after smart filing and takes the START status' first transition.
Runtime toggle `openfilz.workflows.active` (controllers always mapped, 404 per request; sweeper
`WorkflowReminderSweeper` self-guards; `Settings.workflowsActive` / `workflowDesignerRoleRequired`).
Security: `AbstractSecurityService.isWorkflowAuthorized` — GET and `POST /tasks/{id}/complete` →
READER/CONTRIBUTOR (the engine binds completion to the candidate list), definition writes →
CONTRIBUTOR (+ `WORKFLOW_DESIGNER` when `require-designer-role`), everything else CONTRIBUTOR; sits above
the DELETE branch. Seams in `service/workflow/` with core defaults: `WorkflowNotifier` (noop → EE
bell), `WorkflowMailer` (`SmtpWorkflowMailer` / `LoggingWorkflowMailer`, bundles `workflow-mail/`),
`WorkflowAccessPolicy` (active file / everyone / initiator), `WorkflowCommentBridge` (noop → EE threaded
comments), `WorkflowActorResolver` (synthetic JWT). No user directory in core: assignees are e-mails
(lower-cased, matched to the `email` claim) or realm roles (`WorkflowRoles` reads them like the
security service). Audit `WORKFLOW_*` actions with `WorkflowAudit` details — **mirror new constants
into the EE `AuditAction` copy**. Tests: `WorkflowSpecValidatorTest`, `e2e/workflow/*IT`
(`AbstractWorkflowIT` + `CapturingWorkflowMailer`; test realm role `WORKFLOW_DESIGNER` on `admin-user`).
With `no-auth=true` there is no caller identity, so the feature answers 401 — like e-Sign.

### Document insights & smart filing (AI)
See `docs/ai-overview.md` for the plain-language explanation of the whole AI surface (chat in-app + external MCP client, reorganisation, auto-filing) and the five deployment profiles — **including the no-LLM ones and what the UI hides in each**; `docs/ai.md` §3b for the internals and the design in `openfilz-enterprise/docs/smart-reorganization.md`. `ai_document_insights` (V1_9) holds
what OpenFilz derives from a file: tier 1 = Tika file metadata captured from the parse indexing/embedding already run
(`TikaService.processResource(path, resource, onMetadata)`, `TikaFileMetadata`, `DocumentInsightStore`); tier 2 = the model's
category (closed list `openfilz.ai.insights.categories`) / summary / keywords / language / entities (`AiDocumentInsightService`,
bounded queue, daily cap, backfill `POST /api/v1/ai/insights/backfill`; `NoOp…` + `DocumentInsightConfig` = native-safe runtime
toggle `openfilz.ai.insights.active`; mirrored to OpenSearch `category`/`summary`/`language`). `openfilz.ai.insights.classifier.mode`
(`llm` | `prototype` | `learned` | `auto`) puts the `CategoryClassifier` seam in front of the model: `PrototypeCategoryClassifier`
names the category by nearest embedded description (no chat model, category-only row); `LearnedCategoryClassifier` lets the
nearest labelled documents vote with their stored category (the model's and the user's labels, `learned.learn-from`), descriptions
as cold start — `PATCH /documents/{id}/insights {category}` is the user's correction that teaches it (final: the worker's later writes keep it — `DocumentInsightStore` SQL guards on `model = 'user'`); `auto` keeps the local
verdict above `min-confidence` and asks the model otherwise; `CategoryClassifierBenchmark` (test sources, `-Dbench.dir=`)
measures all of them on a labelled corpus — see `docs/ai.md` §3c (real library: learned 84–88 %, descriptions 47 %). Whatever the
mode, the bean is wrapped in `FileNameAwareCategoryClassifier`: a name that says its kind (`FileNameKindHints`, multilingual
lexicon — `CNI recto.jpg`, `Facture 2026.pdf`, `.xlsx`) wins, and a file with **no text** (photo, scan without OCR) is `other`
rather than a near-random kind embedded from its bare name; the stored `model` stays the delegate's name. The by-kind planner
names new folders in the folder names' language, else the request's `language` (UI language), else the deployment default. Reorganisation by kind without a model: `CategoryReorganizationPlanner`
(`POST /ai/reorganization/by-kind`, tool `proposeReorganizationByKind`) splits mixed folders into one sub-folder per kind
(`reorganization.split-*`) as an ordinary stored plan; `FilingStrategyBenchmark` compares the stage-1 strategies offline.
`GET /documents/{id}/insights`,
`getMetadata` block, `queryDocuments(category)`. Smart filing (`openfilz.ai.auto-file.active`, `DefaultAutoFileService` +
`NoOp…` + `AutoFileConfig`): `autoFile` on `/upload`, `/upload-multiple`, TUS finalize, `writeFile`, or the user's switch
(`user_ai_preferences`, `GET/PUT /settings/ai/preferences`); the neighbour vote on the vector store (live `documents.parent_id`,
never the chunk metadata; neighbours lying at the root never vote — a file at the root is unfiled; only neighbours of the
document's tier-2 category vote, only those within `neighbour-min-relative-similarity` of the best hit, and the winning folder
must be a home for that kind — dominant category = the document's at ≥ `neighbour-min-folder-purity`, and/or by similarity
(`auto-file.coherence`, one vector query filtered on the folder's files, no category needed; `stage1: fit` re-ranks by
purity × closeness) — else the vote is discarded, so a mixed dumping ground never wins on headcount), then the rule
(`rule-folders`: a known kind with no home goes to the scope's folder for that kind, found by name in any language or created
from the `CategoryFolderNames` table in the language of the existing folder names; stage `RULE`, no model), then the model
(both through `AiFallbackChain.callWithFailover`, like tier-2 insights; the filing waits for the tier-2 row on the in-process
`InsightCompletionSignal` the insight worker completes at every terminal write, 5 s fallback re-read, no 500 ms polling), applied as a one-item `AiReorganizationPlan` (`origin = AUTO_FILE`, `document_id`,
`details`, V1_10) via `ReorganizationPlanService.fileDocument`; `/api/v1/ai/auto-file/**` (job, undo, filing record),
`fileDocuments` tool (`FilingAiToolsContributor`). Core publishes `DocumentFiledEvent` / `DocumentInsightsReadyEvent`
(Spring events) for the EE webhook producer. Tests: `DocumentInsightsIT`, `DocumentInsightsTier2IT` (AiTestConfig answers the
`INSIGHTS_V1` / `AUTOFILE_V1` prompts), `AutoFileIT`, `AutoFileDecisionTest`, `InsightResultTest`, `TikaFileMetadataTest`.
Any contributor that opts into the chat must also be excluded in `AiRealLlmE2EIT` (small model).

**Seams + extras (2026-09-15, `feat/smart-reorg-end`).** Four seams let an extension shape the pipeline without core
changes: `service/filing/DestinationRule` (a rule stage before the neighbour vote — scope override, target path, dry run,
excluded folders; stage `POLICY`), `service/filing/FilingFeedback` (per-folder weights in the vote + undo notifications),
`service/insight/InsightsPolicy` (may this document be enriched, may a model read it, which kinds never leave — consulted by
the tier-2 worker, at every filing entry point and before filing's model stage — a barred document, a blocked kind, or an
unknown kind while kinds are blocked is never sent to the model, `SKIPPED` at stage `MODEL`; permit-all in core) and `service/insight/CategoryTaxonomy` (the kind
list with descriptions that the prompt, the prototype classifier, `Settings.aiInsightsCategories` and the category
correction read; `PropertiesCategoryTaxonomy` in core). Also: the per-user Inbox (`V1_12`, `openfilz.ai.auto-file.inbox.*`,
`InboxScopeRule`, `POST /api/v1/ai/auto-file/inbox`), `category` / `language` search filters on both search paths +
`GET /api/v1/ai/insights/facets`, and the `openfilz-cloud` provider for `openfilz.ai.insights.model`
(`openfilz.ai.cloud.url` / `.api-key`, an OpenAI-compatible gateway).

### Settings API
- **SettingsController** (`/api/v1/settings`) — exposes app config and user preferences to frontend

### Document Suggestions
- **DocumentSuggestionController** (`/api/v1/suggestions`) — autocomplete/search suggestions
- Supports filter and sort inputs

### Document search (`searchDocuments`)
- Two back ends, one filter vocabulary: `DefaultDocumentSearchService` (database, `DocumentSearchUtil.toListFolderRequest`)
  and `OpenSearchDocumentSearchService` (`openfilz.full-text.active=true`, `OpenSearchQueryService.addFilterClauses`).
  Filters: `type` (FILE / FOLDER — in the index, folders are the entries without `extension`), `contentType` (one or several
  comma-separated patterns, exact or prefix with `%`, like `ListFolderRequest.contentTypes`), `extension`, `createdBy`,
  `updatedBy`, `parentId`, `size`, `createdAt|updatedAt` + `After|Before` (ISO date bounds), `metadata.<key>`, the insight
  facets `category` / `language`. On OpenSearch any other field keeps the generic `<field>.keyword` term clause (EE fields).
- **Metadata patterns** (`utils/MetadataCriteria`): a metadata criterion whose value is a string holding `%` or `*` is a
  case-insensitive pattern (`?` = one character, `_` / `\` literal, bare `%` = key exists) on all three paths — REST
  `ids-by-metadata` + AI `searchByMetadata`, GraphQL `metadata` (`ListFolderCriteria`), `searchDocuments` `metadata.<key>`.
  **Keys and values always match case-insensitively** (exact values too). **A string criterion without wildcard also
  matches the typed value it spells and a list containing it** (`MetadataCriteria.Alternative`: `"true"`/`"false"`/`"null"`
  any case, a strict JSON number literal — `"42"` finds `42`, `"042"` stays a string; clients send strings, machine writers
  such as e-Sign `_readOnly`, migration columns or workflow `SET_METADATA` store typed JSON); a criterion already typed
  (boolean / number / object / list / null from an API client) stays one exact containment. SQL reads `(lower(metadata::text)::jsonb)`
  (`SqlUtils.caseInsensitiveMetadata`, GIN-indexed by `V1_19` — keep the expression identical to the index):
  `@> lower(:criteria)::jsonb` for the typed part + one `@> ANY(ARRAY(SELECT jsonb_array_elements(lower(:malt_i)::jsonb)))`
  per string criterion (a bound JSON array of its spellings, scalar and one-element-list forms — still one GIN search
  each; **from `SqlUtils.METADATA_OR_FORM_FROM` = 5 string criteria, `(col @> lower(:malt_i_0)::jsonb OR …)` instead**:
  the planner can't see inside the array and falls to a seq scan from 5 of them, ~230 ms at 500 k documents, linear;
  the OR-ed form keeps the index; below 5 the array form is kept, its recheck evaluating the column expression once) + `?& :mkeys` + one bound `->> :mk_i ILIKE :mv_i` per pattern
  (`SqlUtils.appendMetadataCriteria` / `bindMetadataCriteria`); OpenSearch = case-insensitive `term` / `wildcard` on
  `metadata.<key>.keyword`, plus a lenient `match` on the field itself (where the document has no keyword value) for a
  value spelling a boolean / number — such keys are mapped `boolean` / `long` / `float` with no `.keyword`; `exists` on
  the field for a bare wildcard; a pattern on a boolean / numeric key finds nothing there (the database path does) — all over every spelling of the key the documents use
  (field names are case-sensitive there): the `OpenSearchQueryService.metadataKeySpellings(keys)` seam, answered by
  `IndexedMetadataKeys` (`OpenSearchMetadataKeys`: the keys of the index **mapping** — `metadata` is a dynamic object, so
  one cluster-state read per search lists every spelling ever indexed, whatever the corpus size; never a scan of the
  documents carrying the key). An EE query service overrides the seam the same way. Limits: 10 criteria, 100-char keys,
  200-char patterns (400).
- **Name search** (`nameLike`, the database `searchDocuments` / suggestions): `name ILIKE '%…%' ESCAPE '\'` with the
  value escaped (`SqlUtils.escapeLike`) — `_` and `%` in a name are literal. On OpenSearch, `name_suggest` is indexed
  through `DocumentSearchUtil.splitWithSpaces` (`_` / `-` / camelCase → words), so the name clauses split the query the
  same way (`abc_123` → `abc 123`); the content clause keeps the query as typed.
- **Metadata key suggestions**: `GET /documents/metadata-keys` (`MetadataKeyController` → `MetadataKeySuggestionService`
  → `DocumentDAO.listMetadataKeys`): most frequent keys of the active documents the caller sees, under `SET LOCAL
  statement_timeout` (timeout → `[]`, cached too), Caffeine `AsyncCache` (one load per scope at a time) per `DocumentDAO.metadataKeysCacheScope()` (core: one entry; an
  extension with per-user documents overrides it and `metadataKeysAccessPredicate()`). `openfilz.metadata.key-suggestions.*`
  (`enabled` read per request → 404, `max-keys` 200, `cache-ttl` 2m, `statement-timeout` 3s, `excluded-keys` [sha256]).
  Tests: `MetadataPatternSearchIT`, `MetadataCriteriaTest`, `MetadataKeySuggestionServiceTest`, `FullTextDefaultSearchIT.testSearchMetadataPatternFilters`.
- The index stores `contentType` (keyword) since 2026-09; `DefaultIndexNameProvider` adds the mapping to older indexes at
  startup (`IndexMappingsProvider.additiveProperties()`), but entries indexed before carry none: the `contentType` filter
  also matches them by extension (`ContentTypeMapper.extensionsMatching`).
- Sort (`OpenSearchService.SORT_FIELDS`): `name` (keyword sub-field), `type` (= extension), `extension`, `contentType`, `size`,
  `createdAt`, `updatedAt`, `createdBy`, `updatedBy`; any other field is ignored (it would fail the query); no sort =
  relevance. The id breaks ties so pages stay stable.
- With a text query, the OpenSearch path highlights `content` and returns the extract as `contentSnippet` (matches in
  `<mark>`, ~160 characters); the database path returns none.
- Tests: `FullTextDefaultSearchIT` (database) — `FullTextOpenSearchIT` extends it, so every filter / sort test runs on both.

### Dashboard Statistics
- **DashboardController** (`GET /api/v1/dashboard/statistics`)
- Total files/folders, storage usage by content type, file type distribution
- **DocumentDAO** methods: `countFilesByType()`, `getTotalStorageUsed()`, etc.

---

## 9. REST API

### Core Endpoints
```
POST   /api/v1/documents/upload
POST   /api/v1/documents/upload-multiple
GET    /api/v1/documents/{id}
GET    /api/v1/documents/{id}/download
PUT    /api/v1/documents/{id}/replace-content
PUT    /api/v1/documents/{id}
DELETE /api/v1/documents/{id}
POST   /api/v1/documents/move
POST   /api/v1/documents/copy
POST   /api/v1/documents/rename
GET    /api/v1/folders
POST   /api/v1/folders
GET    /api/v1/audit
POST   /api/v1/audit/integrity/campaigns        Integrity campaigns (see §8 Integrity ledger and campaigns)
GET    /api/v1/audit/integrity/campaigns[/{id}] | /api/v1/audit/integrity/documents/{id}
GET    /api/v1/dashboard/statistics
GET    /api/v1/settings
GET    /api/v1/suggestions
GET    /api/v1/pdf/{id}/info          PDF tools (see docs/pdf-tools.md)
POST   /api/v1/pdf/merge | /split | /organize | /rotate
POST   /api/v1/files/{id}/unzip        ZIP extraction (see §8 ZIP extraction)
GET    /api/v1/workflows/definitions | /instances | /tasks/mine   Workflows (see docs/workflows.md)
POST   /api/v1/workflows/instances | /tasks/{id}/complete | /tasks/{id}/reassign | /instances/{id}/cancel
```

### TUS Endpoints
```
POST   /api/v1/tus                    Create upload
HEAD   /api/v1/tus/{uploadId}         Get upload progress
PATCH  /api/v1/tus/{uploadId}         Upload chunk
POST   /api/v1/tus/{uploadId}/finalize  Complete upload
DELETE /api/v1/tus/{uploadId}         Cancel upload
```

### Favorites
```
POST   /api/v1/favorites/{documentId}          Add favorite
DELETE /api/v1/favorites/{documentId}          Remove favorite
PUT    /api/v1/favorites/{documentId}/toggle   Toggle favorite
GET    /api/v1/favorites/{documentId}/is-favorite  Check status
```

### Recycle Bin
```
GET    /api/v1/recycle-bin            List deleted items
GET    /api/v1/recycle-bin/count      Count deleted items
POST   /api/v1/recycle-bin/restore    Restore items
DELETE /api/v1/recycle-bin            Permanently delete
DELETE /api/v1/recycle-bin/empty      Empty recycle bin
```

### Thumbnails & OnlyOffice
```
GET    /api/v1/thumbnails/img/{documentId}      Get thumbnail
GET    /api/v1/onlyoffice/config/{documentId}   OnlyOffice config
POST   /api/v1/onlyoffice/callback/{documentId} OnlyOffice callback
GET    /api/v1/onlyoffice/status                Check status
GET    /api/v1/onlyoffice/supported             Check file support
```

---

## 10. Data Flow — Upload

1. DocumentController.uploadDocument(FilePart, parentId, metadata)
2. DocumentServiceImpl.uploadDocument()
   - Validate duplicate names, validate parent exists, check quota
3. SaveDocumentService.saveFile()
   - StorageService.saveFile() → FileSystem or MinIO
   - DocumentDAO.create() → PostgreSQL
   - ChecksumService.calculate() (if enabled)
   - ThumbnailPostProcessor.process() (if active)
   - MetadataPostProcessor → OpenSearch
   - AuditService.createAuditLog(UPLOAD)
4. Return UploadResponse

All reactive (Mono), non-blocking.

---

## 11. Configuration Properties

```yaml
spring:
  application.name: openfilz-api
  threads.virtual.enabled: true

  r2dbc:
    url: r2dbc:postgresql://...
    pool: {initial-size: 5, max-size: 10}

  security.oauth2.resourceserver.jwt:
    jwk-set-uri: http://keycloak:8080/realms/.../protocol/openid-connect/certs

  graphql.http.path: /graphql/v1
  flyway.url: jdbc:postgresql://...

storage:
  type: local                          # local | minio
  minio:
    endpoint: http://localhost:9000
    access-key: minioadmin
    secret-key: minioadmin
    bucket-name: dms-bucket
    versioning-enabled: false

openfilz:
  security:
    no-auth: false
    worm-mode: false
  tus:
    enabled: true
  soft-delete:
    active: false
  calculate-checksum: false
  quota:
    file-upload: 0                     # MB, 0 = no limit
    user: 0                            # MB, 0 = no limit
  thumbnail:
    active: false
    gotenberg-url: http://gotenberg:3000
    storage:
      use-main-storage: true
      minio.bucket-name: dms-thumbnails
  audit:
    chain:
      enabled: false
      algorithm: SHA-256
  integrity:
    campaign:
      active: ""                       # empty = off, except under worm-mode (on)
      cron: "0 30 2 * * *"
      mode: SAMPLE                     # SAMPLE | FULL
      max-documents: 500
      max-duration: PT1H

onlyoffice:
  enabled: false
  document-server:
    url: http://onlyoffice
  jwt:
    secret: secret

server.port: 8081
```

---

### Adding a configuration property (env var) — the wiring checklist

A `${VAR:default}` placeholder in `application.yml` reaches a container **only where it is listed**:
Compose passes the keys a service names, and the Helm chart what its deployment template names.
Every new variable is therefore added, in the same change, to:

1. `deploy/docker-compose/docker-compose.yml` (base) or `docker-compose.ai.yml` (AI overlay) — CE local / demo,
2. `deploy/docker-compose/dokploy/compose.yaml` — CE Dokploy,
3. `openfilz-enterprise/docker/dokploy-compose-ee.yml` — EE Dokploy (the enterprise repo),
4. `deploy/helm/openfilz-api/values.yaml` + `templates/deployment.yaml` — Helm,
5. the env examples (`deploy/docker-compose/.env.example`, `dokploy/.env.example`, EE `docker/.env.dokploy-ee`)
   and the variable table of `docs/admin-guide.md`.

Then run the check, which lists every AI / MCP / `OPENFILZ_SECURITY_` placeholder missing from a target (exit 1 on a gap;
`--prefix`/`--all` widen it, `--ee` adds the enterprise compose):

```bash
python deploy/check-env-wiring.py --ee ../openfilz-enterprise/docker/dokploy-compose-ee.yml
```

and render what changed (`docker compose -f … config -q`, `helm template t deploy/helm/openfilz-api --set ai.active=true`):
a volume block pasted inside `environment:` once shipped as an invalid overlay that only `config` caught.

## 12. Key Concepts

**Layered:** Controllers → Services → DAOs → Database/Storage
**Reactive:** WebFlux, R2DBC, Project Reactor
**Storage Abstraction:** Single interface, multiple implementations
**Security:** OAuth2/JWT with role-based authorization
**Audit:** Full operation tracking with optional hash chain verification
**WORM Mode:** Compliance-ready read-only mode
**Bucket Versioning:** MinIO versioning support for file replace operations
**TUS Protocol:** Resumable/chunked uploads for large files
**Soft Delete:** Recycle bin with auto-cleanup
**Thumbnails:** Server-side generation via Gotenberg/PDFBox

---

## 13. For Developers

**Add REST endpoint:**
1. Create DTOs (request, response)
2. Add method to DocumentService
3. Implement in DocumentServiceImpl
4. Add controller method

**Add GraphQL query:**
1. Add to document.graphqls
2. Add @QueryMapping

**Change storage:**
1. Implement StorageService
2. Use @ConditionalOnProperty
3. Add config

**Modify security:**
1. Extend AbstractSecurityService
2. Register with condition
3. Update openfilz.security config

---

## 14. GraalVM Native Image

Native images are built via the `spring-boot-maven-plugin` (Paketo Buildpacks).

**Conditional beans are evaluated at AOT (build) time.** `@ConditionalOnProperty` / `@Profile` are resolved when the image is built, not at runtime. Two patterns:
- **Build-time choice (fixed per image):** set the property in `process-aot`.
- **Runtime toggle (must flip per deployment without rebuilding):** drop `@ConditionalOnProperty`; mark both implementations `@Service @Lazy`; add a `@Configuration` factory with `@Bean @Primary` that reads the property via `@Value` and returns one impl via `ObjectProvider`. The unused impl is in the binary but never instantiated (its `@PostConstruct` never runs). Reference: `config/StorageConfig.java` (storage local vs minio). Note: `storage.type` defaults to `local`; if minio is needed in native, set `storage.type=minio` in AOT.

**Bean Validation needs reflection registration.** Hibernate Validator binds constraints to type-specific validators loaded reflectively, so they need `allDeclaredConstructors` in `reflect-config.json`, or the first request to a validated endpoint crashes with `No default constructor found`. `@Positive`/`@Negative` and friends are not registered by default — prefer `@Min(1)`/`@Max(-1)` (which use the already-registered `MinValidatorForNumber`) for integers. `@Min`/`@Max` are themselves type-specific: a constraint on a `Double`/`BigDecimal` binds to `Min/MaxValidatorForDouble` etc., which must be registered separately. The JVM never hits this (reflection works there) — only the native build does.

**Charsets & filesystem encoding (native-image.properties):** add `-H:+AddAllCharsets` (some libraries call `Charset.forName("windows-1252")`, absent from GraalVM's default subset) and `-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8` (the builder defaults to a POSIX/US-ASCII locale → `InvalidPathException` for non-ASCII filenames like `é`, `ç`, `ü`). Base64-decoding bytes to a String (e.g. TUS metadata) must pass `StandardCharsets.UTF_8` explicitly.

**Spring Data AOT generates broken R2DBC entity accessors on a clean build (ship a `process-aot` "primer").** With Spring Data 4.0.x, the **first** `spring-boot:process-aot` after a clean generates per-entity `__Accessor_`/`__Instantiator_` classes that are wrong in the native image: a Postgres `BOOLEAN` column reaches the entity's primitive `boolean` field as a `java.lang.Integer` → `IllegalArgumentException: Can not set boolean field … to java.lang.Integer` from `R2dbcEntityTemplate` (other typed columns are affected too). AOT generation is **non-deterministic**: a *second* `process-aot` over unchanged sources omits the accessors (the first run's classes are now on its input classpath), so the reflective path is used and reads work. Net effect: clean builds (CI/release) ship the broken image while incremental dev builds work — the same commit passes native e2e locally and crashes from the pipeline. A `@ReadingConverter Converter<Integer,Boolean>` does **not** fix it when the accessors are present; the JVM never hits it. **Workaround:** run a throwaway `process-aot` *before* the real native build so the build's own pass is always the second run. For container/multistage builds the primer must run **inside** the build container (a host-side primer can't reach a compile that runs in the container) — see `openfilz-enterprise/CLAUDE.md` (backup-api `Dockerfile.native-multistage`).

**Caffeine caches need reflection hints — for BOTH generated families.** `Caffeine.build()` assembles a cache from two families of generated classes and resolves *both* by name from the builder options in effect: `LocalCacheFactory` picks the `BoundedLocalCache` subclass (`SSMSA` for `maximumSize + expireAfterAccess`) via `findClass` + `findStaticVarHandle(clazz, "FACTORY")` (constructor fallback), and `NodeFactory` picks the entry class (`PSAMS` for the same options) via `findClass` + `findConstructor`. Every lookup takes a non-constant class, so native-image cannot intrinsify them and drops the classes as unreachable — the first `build()` dies at runtime with `IllegalStateException: <name>` caused by `ClassNotFoundException` (the JVM is unaffected, so only native deployments hit it). `CaffeineRuntimeHints` registers the **whole `com.github.benmanes.caffeine.cache` package** (declared fields + constructors). Do not narrow it to predicted names: v1.8.7 modelled only the cache family's alphabet (`S W I L M A R`) and shipped an image that still died one frame later on the node family (`P F D …`). Verified in a standalone GraalVM probe: no config → fails on `SSMSA`; cache family only → fails on `PSAMS`; whole package → works.

**Other native fixes:** Flyway migration scanning must use `ClassLoader.getResources()` (plural) instead of Spring's `PathMatchingResourcePatternResolver` to find migrations across multiple JARs (`NativeFlywayMigrationConfig`). Records/DTOs deserialized by Jackson (e.g. `TusUploadMetadata`) need `allDeclaredConstructors/Methods/Fields` in `reflect-config.json`. The audit trail's polymorphic details (`AuditLogDetails` subtypes, read back from JSON by `AuditDAOImpl.getAuditTrail`) are registered by `AuditDetailsRuntimeHints`, which walks `@JsonSubTypes` — declaring a new subtype there is enough; a missing one breaks `GET /audit/{id}` for every document holding such an entry (`WorkflowAudit`, demo 2026-10-06). The global `*.json` `.gitignore` rule is negated by `!native-image-config/**/*.json` so native config JSON stays tracked. Native builds use ~5.6 GB heap each — build sequentially on machines with < 16 GB RAM.

---

## 15. SDK Modules

```
openfilz-sdk/
├── openfilz-sdk-java/              Synchronous Java client
├── openfilz-sdk-java-reactive/     Reactive Java client (WebFlux)
├── openfilz-sdk-python/            Python client
├── openfilz-sdk-typescript/        TypeScript/Node.js client
├── openfilz-sdk-csharp/            C# client
└── openfilz-sdk-samples-test/      Sample code and integration tests
```

---

## 16. Entry Points & APIs

- **API:** `org.openfilz.dms.DmsApiApplication`
- **REST:** `/api/v1/*` (Swagger: `/swagger-ui.html`)
- **GraphQL:** `/graphql/v1`
- **Audit:** `/api/v1/audit`
- **Health:** `/actuator/health`

---

## 17. Build & Test Commands

### Build
```bash
mvn clean install                                    # Build all modules
mvn clean install -pl openfilz-api -am              # Build API only
mvn clean install -Pkube -pl openfilz-api -am       # Docker image (jib-maven-plugin)
```

### Run
```bash
cd openfilz-api && mvn spring-boot:run              # Run API (port 8081)
```

### Test
```bash
mvn test                                            # All tests (Testcontainers auto-starts PostgreSQL/Keycloak)
mvn test -pl openfilz-api                           # API tests only
$env:CI='true'; mvn -q clean verify                # CI-equivalent green build (PowerShell)
```

**OnlyOffice E2E is CI-gated — build with `CI=true` for a clean local run.** `OnlyOfficeEnd2EndIT` boots an `onlyoffice/documentserver` container plus a Chrome/Selenium `BrowserWebDriverContainer`. Its browser tests are annotated `@DisabledIfEnvironmentVariable(named="CI", matches="true")` because they need container-to-host networking that CI doesn't provide, so **CI never runs them** — the authoritative green baseline excludes them. Run locally without that flag and a couple of them flake (Chrome can't reliably fetch `api.js` from the OnlyOffice container); this is orthogonal to anything Spring-side, not a regression signal. Set `CI=true` (PowerShell: `$env:CI='true'`) to skip exactly those tests; nothing is `@EnabledIfEnvironmentVariable`, so `CI=true` never turns tests on.

### Coverage
The merged JaCoCo report (unit + integration via failsafe) is produced by `verify` at `openfilz-api/target/jacoco/jacoco.csv`. Measure locally with `$env:CI='true'; mvn -q clean verify` (CI=true gates the flaky OnlyOffice ITs above; ensure `JAVA_HOME` points at a real JDK 25). A full run is ~12 min across the Postgres/Keycloak/MinIO/OpenSearch/Gotenberg testcontainers. JaCoCo line-missed counts only lines with zero instructions (partially-covered lines count as covered), so to find cheap wins target fully-uncovered lines (`ci==0 and mi>0` in `jacoco.xml`) — typically error/edge branches in `service.impl`, reachable with Mockito (stub async clients to throw to hit catch blocks) + `ReflectionTestUtils.invokeMethod` for private helpers. Use `doReturn(...).when(...)` for methods returning `Mono<? extends X>` (wildcard capture breaks `thenReturn`). Note: the committed coverage badge under `.github/badges/` can read low/misleading versus real merged coverage — trust the merged CSV, not the badge.

### Spring Boot 4 / Jackson 3 notes
The codebase targets Spring Boot 4 (Spring Framework 7, Jackson 3, Testcontainers 2). Non-obvious points when bumping deps or adding tests:
- **Test client:** `@SpringBootTest(RANDOM_PORT)` no longer auto-provides a server-bound `WebTestClient`; `@AutoConfigureWebTestClient` (relocated to `org.springframework.boot.webtestclient.autoconfigure`) only builds a mock-bound client. Provide a `@Lazy WebTestClient.bindToServer().baseUrl("http://localhost:" + env.getProperty("local.server.port"))` bean in the shared test config (see `GraphQlTestConfig`).
- **Spring Boot 4.2 / Framework 7.1 bound multipart by default** (1 MB per part, 50 parts). `@EnableWebFlux` (`WebFluxConfig`) keeps Boot's codec customizers out, so `spring.webflux.multipart.*` alone does nothing here: `MultipartReaderLimits.apply` copies `max-disk-usage-per-part` and `max-parts` onto the server readers, and `application.yml` sets both to `${OPENFILZ_MULTIPART_MAX_PART_SIZE:-1}` / `${OPENFILZ_MULTIPART_MAX_PARTS:-1}` (no limit, quotas decide). An over-limit request answers 413 (`GlobalExceptionHandler`: `DataBufferLimitException`, `DecodingException` "Too many parts"). Tests: `MultipartLimitsIT`, `MultipartLimitsRefusalIT`. Any other app with `@EnableWebFlux` that receives files needs the same call.
- **Framework 7.1.0 multipart parser defect (workaround in place, remove once fixed upstream).** `MultipartParser` calls `buffer.split(endIdx - 1)`; when a network buffer starts with the last byte of a boundary line (`\n` of its CR LF, or the second `-` of the close delimiter) that is `split(-1)`: `IndexOutOfBoundsException`, a 500 on any upload, at random since it depends only on how the socket cut the body (it also leaks the buffer). `MultipartBoundaryChunking` (an `HttpHandlerDecoratorFactory` bean in `WebFluxConfig`, so ahead of the exchange: `@RequestPart`, `getMultipartData()` and `PartEvent` readers all see it) re-cuts `multipart/*` bodies: the `\n` and `-` bytes a buffer starts with move onto the buffer before, at most boundary length + 6 of them (enough, and a body of dashes is not gathered in memory); a boundary made of hyphens only is refused with a 400. `MultipartBoundaryChunkingTest.framework71FailsWhenABufferStartsWithTheEndOfABoundaryLine` fails the day the framework is fixed: drop the class then. Every other WebFlux app on Boot 4.2 that receives multipart needs the same decorator. `GlobalExceptionHandler` answers 413/400 for `DataBufferLimitException` / `DecodingException` only when the multipart reader raised them (its classes at the top of the stack): from a `WebClient` call they stay a 500.
- **Windows-only upload hang:** Netty 4.2 FFM buffers break the JDK `AsynchronousFileChannel` on Windows (netty#16071), silently hanging multipart upload/download tests. Run tests with `-Dio.netty.noPreferDirect=true` (surefire/failsafe argLine) AND avoid `DataBufferUtils.write(flux, Path)` (async channel) for received network buffers — use the `WritableByteChannel` overload. Linux is unaffected, so CI can pass while Windows dev hangs.
- **Module splits (beans silently missing):** `WebClient.Builder` → add `spring-boot-webclient`; Flyway → `spring-boot-starter-flyway` (not `flyway-core`); OAuth2 → `spring-boot-starter-security-oauth2-resource-server`. Auto-config relocations: `o.s.b.autoconfigure.r2dbc.*` → `o.s.b.r2dbc.autoconfigure.*` (data-r2dbc classes also renamed: `R2dbcDataAutoConfiguration` → `DataR2dbcAutoConfiguration`); `FlywayConfigurationCustomizer` → `o.s.b.flyway.autoconfigure.*`; `o.s.b.web.reactive.error.DefaultErrorAttributes` → `o.s.b.webflux.error.*`.
- **Testcontainers 2:** modules renamed with `testcontainers-` prefix (`testcontainers-postgresql`, `-junit-jupiter`, `-minio`, `-r2dbc`, `-selenium`); drop any pinned 1.x `testcontainers-bom`.
- **Jackson 3 (`tools.jackson`):** annotations stay `com.fasterxml.jackson.annotation`; `JsonProcessingException` → unchecked `tools.jackson.core.JacksonException` (drop now-impossible `catch (IOException)`). Mappers are immutable: build via `JsonMapper.builder()...build()`; declare the `@Primary` codec bean as `JsonMapper`; java-time support is built in (drop `JavaTimeModule`/`jackson-datatype-jsr310`). Immutable mappers kill runtime `registerSubtypes()` — core exposes a `JsonMapperCustomizer` hook for that. `JsonNode.fields()` → `properties()`, `asText()` → `asString()`. The `spring.jackson.serialization.write-dates-as-timestamps` property fails binding in Boot 4 — it moved to `spring.jackson.datatype.datetime.write-dates-as-timestamps` (don't leave an empty `serialization:` key — it crashes startup). For optional numeric request fields, set `spring.jackson.deserialization.fail-on-null-for-primitives=false` (Jackson 3 fails null→primitive by default). Library modules with explicit `com.fasterxml.jackson.core:jackson-databind` → `tools.jackson.core:jackson-databind`; generated openapi SDKs stay on Jackson 2.
- **Spring 7 API breaks:** `HttpHeaders.containsKey` → `containsHeader`; reactive `access()` lambdas must return `Mono<AuthorizationResult>`; `HttpStatus.resolve(413)` is now `CONTENT_TOO_LARGE` (not `PAYLOAD_TOO_LARGE`); `jackson2JsonEncoder()` → `jacksonJsonEncoder()`.
- **Versions known good:** Spring Boot 4.2.0 (Spring Cloud 2026.0.0, Spring AI 2.1.0, springdoc 3.2.1 / swagger-core 3.0.0; Spring AI 2.1's `TikaDocumentReader` needs Tika 4, so `DocumentAiTools` parses with Tika directly and keeps that reader's `ExtractedTextFormatter`), graphql-java-extended-scalars 24.0 (with managed graphql-java 25), tika 3.3.1 + pdfbox 3.0.7 (must match), opensearch-java 3.9.0, jjwt 0.13.0. MinIO kept at 8.6.0 (9.x is a full client rewrite — a separate migration). jjwt has no Jackson 3 adapter and stays on Spring-managed Jackson 2.

### Spring AI 2.0 notes (AI document chat)

The AI feature (`openfilz.ai.active=true`) runs on Spring AI 2.0. Five things bite when upgrading from 1.x:
- **Provider `enabled` flags are gone.** `spring.ai.<provider>.chat.enabled` no longer exists; each provider's auto-configuration is gated on `spring.ai.model.chat` / `spring.ai.model.embedding` (value = provider name, or `none`), and those conditions are `matchIfMissing = true` — so with both the Ollama and OpenAI starters on the classpath and no selector set, **both** providers' models get created. `AiModelProviderEnvironmentPostProcessor` derives the selectors so that `openfilz.ai.active` is the single switch: off ⇒ everything `none` (nothing is built, matching the beans, which are all conditional on that flag); on ⇒ chat and embedding resolve independently from the `openfilz.ai.<provider>.<kind>.enabled` booleans (`OLLAMA_CHAT_ENABLED` / `OPENAI_CHAT_ENABLED` …), Ollama winning ties and serving as the fallback when a kind has no switch, since its defaults target a stock local install. An explicit `spring.ai.model.*` always wins (JVM image; native freezes it at `process-aot`). The kinds OpenFilz never uses (`image`, `moderation`, `audio.*`, and Spring AI 2.1's `decision`, whose Ollama/OpenAI auto-configurations match a missing selector) are forced to `none` in both branches (`UNUSED_SELECTORS`, `DecisionModelSelectorTest`); `spring.ai.openai.chat.api=responses` is not supported and `AiFallbackValidator` warns about it. **The recommended setup is one pair** — `OPENFILZ_AI_MODEL=provider:model` + `OPENFILZ_AI_API_KEY` (BYOK default; `openfilz-cloud:default` = managed gateway for insights + smart filing only, chat selector `none`): chat precedence is selector > `<PROVIDER>_CHAT_ENABLED` > the pair > first chain entry > Ollama (`none` with `OPENFILZ_AI_OLLAMA_DEFAULT=false`), and the pair is translated into `openfilz-internal.ai.{chat-model,api-key}.<selector>` / `openfilz-internal.ai.{insights-model,cloud-api-key}` nested placeholder defaults, so the vendor variables still win. Deployment targets pass vendor keys/models **only when set** (bare Compose keys, Helm `with`) — an empty env var would shadow the derived value. The pair never implies `openfilz.ai.active`; a bad value is warned about by `AiFallbackValidator`. The post-processor must stay ordered after `ConfigDataEnvironmentPostProcessor` or the switches read as absent. Tests that mock the models pin `spring.ai.model.*=none`, or the real models collide with the mocks.
- **Embedding providers go through `EmbeddingModels`, never through an `EmbeddingModel` injection.** Three providers: in-process
  (`TRANSFORMERS_EMBEDDING_ENABLED`, nomic-embed-text-v1.5 through ONNX Runtime inside the API — `spring-ai-transformers` only,
  never its auto-configuration), Ollama, OpenAI-compatible (TEI through `OPENAI_BASE_URL`). `EmbeddingModels.effective()` builds the
  in-process model at runtime from the flag — no bean, no condition — so the EE native image (selector fixed at build time = Ollama)
  switches to it too; `TransformersRuntimeHints` + `ai.onnxruntime`/`ai.djl` run-time initialisation carry the JNI. Proven by
  `TransformersEmbeddingIT` (JVM) and EE `EmbeddingOnnxNativeE2EIT` (native container, pgvector Postgres). `EmbeddingProviderBenchmark`
  measures providers; the in-process and Ollama nomic are different vector spaces (cosine 0.94): switching = re-embedding. See `docs/ai.md` §2.
- **The embedding model is a one-time deployment decision — the chat model is not.** The chat LLM is stateless and can be swapped freely; every vector in `vector_store` was produced by one specific embedding model, and vectors from different models are incomparable (changing the model silently breaks similarity search, it doesn't degrade it). `EmbeddingRegistryGuard` records the configured provider/model in `ai_embedding_registry` (`V1_5`, ai-migration) on first AI-enabled startup and on later startups refuses to start (default `openfilz.ai.embedding.validation=fail-fast`; `warn` starts anyway) when the configuration changed while indexed vectors exist — the ways out are restoring the old config or `TRUNCATE TABLE vector_store; DELETE FROM ai_embedding_registry` plus `POST /api/v1/ai/embeddings/backfill` (`EmbeddingBackfillService`: every active file that tags no chunk in `vector_store`, or all of them with `force`, optionally under one folder; `DocumentEmbeddingService.reembed` takes the text from the index or a Tika pass and does not re-run the insights; CONTRIBUTOR, 404 when AI is off; `EmbeddingBackfillIT` runs it on a real `PgVectorStore` over the test pgvector Postgres — the candidate query reads the table, which the in-memory test store could not prove; tools `backfillEmbeddings` / `getEmbeddingBackfillStatus` through `EmbeddingAiToolsContributor`, excluded in `AiRealLlmE2EIT` like the other contributed surfaces; the caller's email reaches both candidate queries, and the protected `candidateJoins` / `bindUserContext` hooks (store: `backfillCandidateJoins` / `bindBackfillUserContext`, reactive — never block in them) are the seam the EE uses to scope a job to the caller's own documents, the core covering the library). It also checks `EmbeddingModel.dimensions()` against the fixed `vector(768)` column (`AiConfig.EMBEDDING_DIMENSIONS`); OpenAI's `text-embedding-3-*` therefore get `spring.ai.openai.embedding.dimensions=768` (native shortening) in `application.yml`. The guard skips when the `spring.ai.model.embedding` selector is `none`/absent (mocked tests), and treats unresolvable dimensions (provider down, mock returning 0) as unknown rather than failing.
- **The frontend follows the backend flag.** `openfilz.ai.active` is surfaced as `aiActive` on `GET /api/v1/settings` (same shape as `thumbnailsActive`), and openfilz-web gates its chat FAB on that — there is no `NG_APP_*` AI toggle to keep in sync.
- **Tool execution moved to a `ToolCallingAdvisor`** on the ChatClient. Only the *auto-configured* `ChatClient.Builder` registers it — a client built from `ChatClient.builder(chatModel)` emits tool-call requests nobody executes. `ChatClientAssembler` registers the advisor explicitly.
- **`ChatModel.getOptions()` must not be null**: `DefaultChatClientUtils` calls `getOptions().mutate()` on every request, so mocked chat models need it stubbed.
- **Swagger annotations clash.** Two copies of the `io.swagger.v3.oas.annotations` package on the classpath make springdoc emit a bogus `"default": ""` on every schema property, which generates uncompilable enum fields (`private TypeEnum type = ;`) in the SDK modules, a failure that surfaces *after* all tests pass. Since springdoc 3.2 (swagger-core 3.0, Boot 4.2) the Jakarta annotations ship as plain `swagger-annotations` (no `-jakarta` artifact any more), the one `openai-java-core` and `anthropic-java-core` bring too, while Spring AI 2.1 (`spring-ai-model`, `spring-ai-client-chat`) still depends on the old `swagger-annotations-jakarta` 2.2.x. The root pom pins `swagger-annotations` to swagger-core's version ahead of the BOM imports and excludes `swagger-annotations-jakarta` from those two Spring AI artifacts in `dependencyManagement`; check with `mvn -pl openfilz-api dependency:tree -Dincludes=io.swagger.core.v3` (one `swagger-annotations`, no `-jakarta`).

### Chat providers & per-user BYOK

Four chat providers ship: **Ollama, Anthropic (Claude), Google Gemini (GenAI/Developer API), OpenAI** — priority when several `openfilz.ai.<provider>.chat.enabled` switches are on: **ollama > anthropic > google > openai** (selector values `ollama` / `anthropic` / `google-genai` / `openai`). Anthropic and Gemini are **chat-only**: embeddings stay Ollama/OpenAI (no Anthropic embeddings API; pgvector schema pinned to 768 dims), and their `embedding.enabled` switches are ignored.

- **Per-user BYOK** (`openfilz.ai.user-settings.enabled` + `AI_SETTINGS_ENCRYPTION_KEY`, both read at *runtime* — native-safe): users override the chat model via `/api/v1/settings/ai` (`AiSettingsController`); keys stored AES-256-GCM (`AiSettingsCipher` on the reusable `utils/SecretKeyring`: `v2:<kid>:` values, previous keys in `AI_SETTINGS_ENCRYPTION_PREVIOUS_KEYS`, start-up rewrite by `AiKeyReencryptionRunner` over every `AiSecretReencryption` bean, unreadable = `AiKeyUnreadableException` = 409 `AI_KEY_UNREADABLE`) in `user_ai_settings` (ai-migration `V1_6` — `V1_5` is the embedding registry). `UserChatClientResolver` builds provider `ChatModel`s **programmatically** via the `*Setup.setupSyncClient/setupAsyncClient` helpers and caches them per user (Caffeine, config-hash invalidation). A user's `OPENAI_COMPATIBLE` base URL goes through the `AiBaseUrlPolicy` seam (core `SchemeOnlyAiBaseUrlPolicy`, replaced by a `@Primary` bean) at save, test, model listing and each build from the stored row; it may resolve the host, so call it off the event loop. A new path that calls a user-given address must go through it (`AiSettingsBaseUrlPolicyTest`).
- **Both sync AND async vendor clients must be passed** to `OpenAiChatModel.builder()` / `AnthropicChatModel.builder()` — a missing one is self-built from env vars and fails with "at least one credential source must be specified" when only a BYOK key exists.
- **Never hand the OpenAI SDK a null base URL or key, and give it the API root with `/v1`.** Given null it reads `OPENAI_BASE_URL` / `OPENAI_API_KEY` from the environment (the deployment's endpoint and key), and it appends `/chat/completions` to the base URL as it is: `https://api.openai.com` without `/v1` is a 404 on every call. `UserChatClientResolver.buildChatModel` pins a personal `OPENAI` model to the platform (`OpenAiBaseUrls.PLATFORM`) whatever its row carries and refuses an `OPENAI_COMPATIBLE` one without an address; a model of the deployment's own configuration (the primary rebuilt at runtime, chain entries, the insights model) goes through `buildDeploymentChatModel` / `AiFallbackChain.baseUrl`, i.e. `spring.ai.openai.base-url`, where the bare platform host is completed with `/v1` (`openfilz-internal.ai.openai-base-url` in `AiModelProviderEnvironmentPostProcessor`, for Spring AI's own beans too) and any other address is used as written. Tests: `OpenAiBaseUrlTest`.
- **There is no `ChatClient` bean.** `ChatClientAssembler.assemble(model, tools)` builds the client per request with a **fresh `DocumentAiTools` from `DocumentAiToolsFactory`** — the doc-link registry is per-turn state (the old singleton cross-contaminated concurrent users), and per-request tools route `describeImage` to the user's model.
- **Conversations are user-owned**: stamped `created_by`, filtered on list, 404 on foreign access; `created_by IS NULL` legacy rows stay visible to everyone.
- **Native image**: Spring AI 2.0's `AnthropicChatModel` wraps the official `com.anthropic:anthropic-java-core` SDK, which ships **no** GraalVM metadata → `AnthropicSdkRuntimeHints` (jar-scan registrar like `PoiOoxmlRuntimeHints`) registers `com.anthropic.models/core`. The Google GenAI SDK bundles complete `META-INF/native-image` configs + Spring ships `GoogleGenAiRuntimeHints`. A real native build validation is still pending (release pipeline).

### AI security (per-user access policy) & native-safe runtime toggle

- **`openfilz.ai.active` is a RUNTIME toggle — never a bean condition.** No AI bean carries `@ConditionalOnProperty` anymore (bean conditions are evaluated at build time in GraalVM native images). Instead: `AiProperties.active` is bound at runtime; the two controllers are always mapped and return 404 per request when off; every other AI bean is `@Lazy` (so a disabled deployment never initializes the pipeline and a JVM deployment without provider models never resolves them); `EmbeddingRegistryGuard` (eager runner, `ObjectProvider` deps) and `aiFlywayCustomizer` self-guard on the flag at runtime. Native images must run `process-aot` with `-Dopenfilz.ai.active=true` so the Spring AI provider auto-configurations (still selector-gated) are compiled in — the EE collaboration pom does this in both native profiles.
- **`openfilz.ai.chat.active` is the chat-only kill switch** (default true, read per request). Off = `AiChatController` + `AiSettingsController` answer 404 and `Settings.aiChatActive` is false, so the web apps hide the chat FAB, the panel and "Organise with AI" (`SettingsService.isAiChatActive`, `AiOrganizeAccessService`); embeddings, insights, smart filing, `by-kind` reorganisation and MCP are untouched. It exists so a `prototype`/`learned` deployment can also set `spring.ai.model.chat=none` and run with **no LLM**: `UserChatClientResolver` takes `ObjectProvider<ChatModel>` (never a required injection) so `AiDocumentInsightService` / `DefaultAutoFileService` still build, and only an actual model request fails, naming what needs one. `AiChatDisabledIT` pins it (chat+BYOK 404, `aiActive` true / `aiChatActive` false, by-kind still answering with no `ChatModel` bean). `Settings.aiChatUnavailableReason` says why the chat is off while AI is on: `DISABLED` (this switch) or `NO_MODEL` (`UserChatClientResolver.hasDefaultChatModel()` false — e.g. `openfilz-cloud` alone or `spring.ai.model.chat=none`; a recognised provider bean compiled into a native image is ignored under a runtime `none`, mocks are trusted); `aiChatActive`/`aiUserSettingsEnabled` are false in both cases — except that per-user BYOK (`openfilz.ai.user-settings.enabled`) never reports `NO_MODEL`, since each user can bring their own key. See `docs/ai-overview.md` §6.3. **Model precedence** (`UserChatClientResolver`, `AiModelSource`, surfaced per caller as `Settings.aiModelSource`): `PERSONAL` (BYOK row) > `ORGANISATION` (the `DefaultChatModelSource` seam: a model set at runtime for everyone; core `NoDefaultChatModelSource` has none, an extension's `@Primary` bean answers from memory and moves `version()` on every change) > `DEPLOYMENT` > `NONE`. The fallback in `resolve()` is lazy (`switchIfEmpty`), so a personal key works with no server model; `hasDefaultChatModel()` counts the source; `deploymentDefault()` is the deployment model alone. Nothing resolving throws `AiNoModelException` (extends `IllegalStateException`), mapped once in `GlobalExceptionHandler` to **409 `{"code":"AI_NO_MODEL","userKeysAllowed":…}`** (JSON even on the SSE endpoint); `AiChatServiceImpl` resolves the model before creating the conversation or emitting, so the 409 precedes the stream; the operator message is logged at most once a minute. `AiDocumentInsightService` / `DefaultAutoFileService` cache their model with `defaultModelVersion()` and resolve again when it moves (a removed model is never called again; `OPENFILZ_AI_INSIGHTS_MODEL` stays first). **`openfilz.ai.ollama-default`** (`OPENFILZ_AI_OLLAMA_DEFAULT`, default true): false makes "nothing configured" resolve the chat selector to `none` instead of Ollama in `AiModelProviderEnvironmentPostProcessor` (an explicit selector, a provider switch, `OPENFILZ_AI_MODEL` or a chain still win), for a deployment that runs no Ollama; chat only, the embedding fallback stays Ollama, since a `none` embedding selector without the in-process model leaves no `VectorStore` and so no chat service. Pinned by `AiNoModelIT` / `AiChatNoModelIT`.
- **`AiAccessPolicy` — the AI feature's per-user document access seam.** The tools resolve documents by name via raw repository queries and read content straight from storage, so endpoint-level authorization alone cannot protect per-document permissions. Every read/modify decision (tool queries, name resolution, content reads, mutations, RAG chunks) goes through `AiAccessPolicy` with the requesting user's email. Core default `PermitAllAiAccessPolicy` (no per-document permissions in CE); the enterprise layer overrides with a `@Primary` policy backed by its ownership/share model. Policy implementations must not rely on the reactive security context (tool threads don't have it).
  Batch variants `readable(ids, email)` / `modifiable(ids, email)` (defaults loop over the single verdicts; the EE policy answers with one query) are what `ReorganizationPlanService` uses — once per folder for the inventory, once per plan for validation — and it skips them entirely when `permitAll()`. `planReorganization` inventories are cached per user + request shape (`ReorganizationInventoryCache`, `openfilz.ai.reorganization.*`: 2 min TTL, dropped after any mutating tool call of that user, 20 productions / 10 min cap); `readDocumentContent` serves the OpenSearch `content` field when full-text is active instead of re-parsing the file; the AI tools' name fallback is a bounded `findTop50By…` scan.
- **Tools are per-user AND carry the caller's `Authentication`.** `DocumentAiToolsFactory.create(chatModel, userEmail, authentication)`; inside the tools every blocking service call goes through `blockWithAuth(...)` which re-establishes the Authentication in the Reactor context — without it, secure DAO overrides in extension layers would see no user on tool threads. `writeFile` goes through `documentService.uploadDocument` (the full upload pipeline: ownership, audit, checksum, indexing), never a raw repository save.
- **RAG retrieval fails closed.** `AiChatServiceImpl.retrieveContext` filters similarity-search chunks by `AiAccessPolicy.canRead(document_id, userEmail)` when the policy is not permit-all; chunks without `document_id` metadata are dropped. Pinned by `AiRagAccessFilterTest`.
- **`AiDocumentQueryService` is user-aware**: `query(request, userEmail)` / `count(request, userEmail)` with protected `appendFromClause`/`bindUserContext` hooks (core: bare FROM, no binding). The enterprise layer overrides them to add the `doc_owner`/`doc_share` joins its `defaultListFolderCriteria` bean references via `:usrId`.

### AI end-to-end tests against a real LLM

`AiRealLlmE2EIT` runs the AI feature against a real model in an Ollama testcontainer — no mocked `ChatModel`/`EmbeddingModel` — covering real embeddings, pgvector similarity search, the streaming chat pipeline through Spring AI's advisor chain, conversation persistence, and real tool dispatch (`createFolder`, `queryDocuments`, `readDocumentContent`). The mock-based `AiChatControllerIT`/`DocumentAiToolsIT` stay as they are: they pin plumbing and tool behaviour cheaply, and they'd never catch an advisor-chain or tool-dispatch regression.

- **Models are chosen for size, not quality.** `qwen2.5:1.5b` (~1 GB) is the lightest model measured to drive the `@Tool` methods reliably — 6/6 correct tool calls on a folder-listing prompt, where `qwen2.5:0.5b` managed 1/5 and 7B managed 5/5 for 4.7 GB. `nomic-embed-text` (~270 MB) gives the 768-dim vectors `AiConfig` configures `PgVectorStore` with.
- **The suite trims the chat tool surface.** `openfilz.ai.chat.excluded-contributors=OrganizeAiToolsContributor,SignatureAiToolsContributor` (`AiRealLlmE2EIT`) keeps the 1.5B model on the document + PDF tools it was measured with: with the 34-tool surface it answered *"I can't assist with that"* or emitted the tool call as text (~2 min per request on CI). The knob is a real deployment setting (small local models), see `docs/ai.md`; e-Sign tools are additionally bound only while `openfilz.signature.active` is on. Since the 19th document tool (`getDocumentActivity`) the suite also sets `openfilz.ai.chat.excluded-tools=getDocumentActivity` to stay on the measured 25-tool surface — **every tool added to `DocumentAiTools` must be excluded there too**, or CI regresses (run 33922064914).
- **The container runs CPU-only.** `OllamaContainer` requests every available GPU by default, which hard-fails on a host without an NVIDIA runtime (CI runners, Docker Desktop on WSL2: `nvidia-container-cli: initialization error`). `SharedOllamaContainer` clears the device requests.
- **Models are pulled once.** The first run pulls ~1.3 GB and commits the populated container to a local image; later runs start from it (~270s → ~110s). Delete `openfilz/tc-ollama-qwen2.5-1.5b:1` to refresh.
- **Assert on side effects, not wording.** Embeddings are deterministic so those assertions are exact; generation is not, so the tool tests check that the folder really exists afterwards and retry through `eventually(...)` — a single unlucky sampling isn't a defect, three in a row is. Chat temperature is pinned to 0.
- **`@DynamicPropertySource` can't drive the provider selectors.** `AiModelProviderEnvironmentPostProcessor` runs during `prepareEnvironment`, before those values exist, so it would read `openfilz.ai.active` as absent and pin everything to `none`, leaving no `ChatModel`. The test sets `spring.ai.model.chat`/`.embedding` explicitly — the documented override.

### MCP server (external AI agents)

`openfilz.mcp.active=true` exposes the **same `@Tool` methods the AI assistant uses** to
external agents (Claude Code/Desktop, n8n, custom agents, Spring AI clients) over
`POST /mcp`, via `spring-ai-starter-mcp-server-webflux`.

- **The MCP layer never defines a tool** — `McpToolCallbackProvider` only adapts the
  `ToolCallback`s harvested from the registered `McpToolContributor` beans. Any capability added
  to a tool object is gained by both the chat assistant and every external agent at once.
- **New tools arrive as an `McpToolContributor`, not by editing the provider.** A contributor
  supplies `bind(userEmail, authentication)` (a `@Tool` object, or `bind(null,null)` for the
  definitions template — which must resolve no `ChatModel`, see the cycle note below) and a
  `name → ToolCapability` map. `DocumentAiToolsContributor` is the core one; the provider merges
  all contributors and applies auth + role + read-only enforcement uniformly, so a new contributor
  inherits every guarantee. This is the seam the EE `CollaborationMcpToolContributor` (share /
  comment tools) plugs into with no core change.
- **Stateless transport** (`spring.ai.mcp.server.protocol=STATELESS`): every request carries
  its own bearer token, so no MCP session outlives the JWT that opened it and scaling needs
  no sticky sessions. SSE is deprecated since Spring AI 2.0.0.
- **Per-call user binding.** `McpAuthenticationWebFilter` parks the already-validated
  `Authentication` in the exchange attributes; `McpConfig`'s `contextExtractor` forwards it
  into the `McpTransportContext`; the tool callback reads it back from
  `ToolContext.getContext().get("exchange")` and builds a fresh user-bound `DocumentAiTools`
  through `DocumentAiToolsFactory`. Identity is never read from tool arguments, and a call
  without it is refused rather than run unbound.
- **OAuth 2.1 discovery** (`McpDiscoveryController`): `/.well-known/oauth-protected-resource`
  (RFC 9728) names `/mcp` + the Keycloak realm as its authorization server; the `/mcp` 401 carries
  `WWW-Authenticate: … resource_metadata="…"` so remote hosts (Claude Desktop, claude.ai, IDE
  connectors) discover it. `/.well-known/oauth-authorization-server` 302-redirects to Keycloak's
  own OIDC document. Both whitelisted, both 404 when `openfilz.mcp.active=false`. A shared public
  PKCE client `openfilz-mcp` (in both realm-exports) is what hosts authenticate with — DCR is
  deliberately off (one client, not one per connecting app); its token carries `realm_access.roles`
  and `groups` so role enforcement applies in either `role-token-lookup` mode. `authorization-server-url` defaults to `KEYCLOAK_REALM_URL`.
- **`/mcp` is JWT-protected simply by not being whitelisted** (`DefaultAuthSecurityConfig` ends
  with `anyExchange().authenticated()`) — but that chain performs **no role check** on it: its
  `.access(...)` manager is scoped to `/api/v1/**` + the GraphQL path. Roles are therefore enforced
  in the **tool layer** instead, and must be: without it a READER-only token was refused
  `POST /api/v1/folders` with 403 while `tools/call createFolder` created the folder (confirmed
  against a live server). Tools call `DocumentService` in-process on a tool thread, so no request
  is ever matched by the security chain.
- **Two independent gates, both must pass.** `AiToolRolePolicy` (+ `ToolCapability`) answers *may
  this caller perform this kind of operation* — mirroring `AbstractSecurityService`, including its
  `hasAllRoles` cases (e-Sign needs CONTRIBUTOR **and** SIGN_REQUESTER; EE share writes need
  CONTRIBUTOR **and** EDIT_SHARE). `AiAccessPolicy` answers *which documents*. The gate lives in
  `DocumentAiTools`, so the **chat assistant is covered too** — it had the same hole, since
  `/api/v1/ai/**` admits READER and the tools checked nothing. `McpToolCallbackProvider` refuses
  earlier via `TOOL_CAPABILITIES` and fails closed on an unclassified tool.
- **`ToolRoleParityWithRestTest` is the anti-drift guard**: it drives both the tool policy and the
  REST `SecurityService.authorize(...)` over every role set and fails if they disagree. Change a
  REST role and it fails until the tool mapping follows.
- **`SecurityService` is injected as `Optional`** — the bean is `@Conditional` and absent under
  `openfilz.security.no-auth=true`. Absent means "authorization is off here", not "no roles";
  requiring it broke every no-auth deployment's tools.
- **Read-only by default** (`openfilz.mcp.mode`, `READ_ONLY` | `READ_WRITE`): an autonomous
  agent mutating a DMS is an explicit opt-in. Mutating tools are withheld from `tools/list`.
- **`@ToolParam(required = false)` matters here in a way it never did for chat.** Spring AI
  defaults `required` to `true`, and the MCP server validates arguments against the generated
  JSON Schema *before* the tool body runs — so an unmarked optional parameter makes the tool
  effectively uncallable (`null trouvé, string attendu`). Mark every optional parameter.
- **`DocumentAiTools.chatModel` is nullable**: an MCP deployment need not run an LLM of its
  own. Only `describeImage` uses it, and it degrades with a message. The class therefore
  declares its constructor explicitly — two candidate constructors (Lombok's plus one written
  out) leave Spring looking for a default one.
- **Never resolve a `ChatModel` while building the tool *definitions*.** Spring AI calls
  `ToolCallbackProvider.getToolCallbacks()` from `toolCallbackResolver` **and** `syncTools`,
  both while those beans are still being created. `McpToolCallbackProvider.templateCallbacks()`
  therefore passes a `null` chat model: asking the `ObjectProvider` for one there instantiates it
  mid-refresh and closes a cycle — `toolCallbackResolver → getToolCallbacks() → ollamaChatModel →
  toolCallingManager → toolCallbackResolver` — which aborts startup with *"dependencies of some
  of the beans form a cycle"*. Definitions are static; only `describeImage`'s *execution* needs a
  model, and that happens on the call path long after startup. It bites hardest in the EE native
  image (AOT bakes the ChatModel bean definition in whatever `openfilz.ai.active` says at runtime),
  but any deployment running the chat assistant and MCP together hits it.
- **Native image:** `spring-ai-mcp` registers the `McpSchema` inner classes itself via
  `META-INF/spring/aot.factories`; `McpRuntimeHints` only covers the ServiceLoader-resolved
  JSON layer. `McpRuntimeHintsTest` fails if that upstream registration ever disappears.
  Core is JVM-only, but these classes are compiled into the enterprise native image. A GraalVM
  tracing-agent run (`openfilz-enterprise/docker/trace-mcp-native-hints.sh`) confirmed the residue
  is exactly those two ServiceLoader SPI files — **no further reflection hints are needed**.
- **Tool surface (core):** 19 document tools in `DocumentAiTools` (incl. `createBlankDocument` and `getDocumentActivity` — the audit trail, AUDITOR-gated), plus two more core contributors — `OrganizeAiToolsContributor` (4 reorganisation tools over `ReorganizationPlanService`: inventory → validated, persisted proposal → user-confirmed apply; the chat appends a `[[reorg-plan:id]]` marker rendered as a proposal card, `/api/v1/ai/reorganization/{id}`; contributed tool objects report side effects via `AiToolTurnEffects`) and `SignatureAiToolsContributor` (4 e-Sign tools: `sendForSignature` via template role binding or default last-page placement, list/status) — whoami (identity + effective
  per-capability permissions, capability `IDENTITY_READ` = any authenticated caller via
  `RoleRequirement.authenticated()`), query/read/path/vision, write/
  create/move/rename, metadata get/search/update/delete, delete (CLEANER), version list/restore,
  downloadDocument (extracted text + a `resource_link` block, see below; shares `extractText`
  with readDocumentContent via `fetchDownload`).
  Each is classified in `DocumentAiToolsContributor.CAPABILITIES` (a `Map.ofEntries`, since >10)
  and driven by `McpProtocolIT.everyAdvertisedToolIsCallable`, which now authenticates as
  `admin-user` (holds CONTRIBUTOR+CLEANER+AUDITOR+SIGN_REQUESTER) so every tool — including the
  CLEANER-gated `deleteDocument` — actually dispatches for the layer-2 trace. The contributed
  surfaces have their own end-to-end suites beside the happy paths: `ReorganizationEdgeCasesIT`
  (inventory limits, malformed plans, argument guards, re-validation on apply, ownership) and
  `SignatureAiToolsLookupIT` (envelope resolution by title, listing filters, empty shelves).
- **Documents are MCP resources (`openfilz://documents/{id}`), and `downloadDocument` is the one
  natively-registered tool.** The adapted `String` route can only emit a single `TextContent`, so
  `McpDocumentResources` (a `@Configuration` in `service/mcp`) hand-builds two stateless
  specifications, merged by Spring AI's autoconfig (`List<SyncToolSpecification>` /
  `List<SyncResourceTemplateSpecification>` beans, flat-mapped with the converted callbacks):
  the `downloadDocument` tool, whose result carries a `resource_link` content block **plus** a
  text fallback (extracted text — so tools-only clients like n8n keep the old behaviour, since a
  server cannot detect resource-link support), and the resource template, whose `resources/read`
  handler serves the raw bytes as a base64 blob over the *same authenticated `POST /mcp`*
  (no out-of-band URL, no second credential). `resources/list` stays empty by design — the list
  is per-deployment, so enumerating documents there would leak. All logic (name resolution, role
  gate, access policy, Tika extraction, byte loading) stays in `DocumentAiTools`
  (`fetchDownload`/`fetchContent`), bound per call — the MCP class is wire shape only, so "the
  MCP layer never defines a tool" holds in substance. Inaccessible ids answer exactly like
  nonexistent ids (`RESOURCE_NOT_FOUND`, no existence oracle); blobs above
  `openfilz.mcp.max-resource-size-bytes` (default 10 MB — base64 inflates responses by a third)
  are refused with a pointer to the browser download. The contributor declares the tool in
  `nativeTools()` so `McpToolCallbackProvider` skips it (it stays in `CAPABILITIES` — still the
  source of truth for role/read-only classification, and the chat assistant keeps its `@Tool`
  method unchanged).
  **Images ride inline:** for an `image/*` document the `downloadDocument` result also carries an
  MCP `image` block (`ImageUtils.toVisionImage`: EXIF orientation applied, longest edge ≤
  `openfilz.mcp.inline-image-max-dimension` = 1568, JPEG, WebP fallback; bytes come back from the
  same `fetchDownload(name, maxBytes)` call that produced the link — one lookup, one access decision,
  one storage read, no Tika pass on a photo; undecodable/oversized/>256 MP → no block, never a failed
  download). claude.ai
  consumes neither `resource_link` nor `resources/read`, but it shows an `image` block to its
  model — the only way it sees a stored photo without an OpenFilz-side vision model.
- **`describeImage` over MCP resolves its model like the chat** (`FailoverChatModel`, bound in
  `DocumentAiToolsContributor.visionModel`): the caller's BYOK or default model via
  `UserChatClientResolver`, every call through `AiFallbackChain.callWithFailover` (tag `VISION`).
  It used to call the bare `ChatModel` bean — in the EE native image the compiled Ollama
  (`OLLAMA_CHAT_MODEL`, compose default `llama3`), so a deployment whose real models are a
  pool-key fallback chain answered every MCP vision call with *"model 'llama3' not found"* while
  the in-app chat failed over fine (Demo EE, 2026-10-13). AI off → the bare bean as before; no
  model for the caller → null → the explicit "unavailable" answer.
- **Binary writes (`McpFileTransferToolsContributor`, `replaceDocumentContent` + `uploadFile`)** take base64, go through
  `DocumentService` from a temp file, and are never bound into the chat. `expectedVersionId` is the agent's optimistic lock (the update
  date stands for the version where versioning is off). A tool argument travels inside one JSON body, and the default 256 KB codec
  limit applies to it, so `McpConfig` replaces the auto-configured route (`webFluxStatelessServerRouterFunction`) to read `/mcp`, and only
  `/mcp`, up to the file limit as base64 plus an envelope, with its own readers; `spring.http.codecs.*` stays untouched. In `READ_WRITE` mode only:
  in `READ_ONLY` no tool takes a file, the route is the transport's own and the ordinary limit applies (`McpReadOnlyModeIT`). Above it: 413,
  on the declared length before reading, else while reading. `McpFileInspector` (the default accepts all, a `@Primary` bean overrides it) sees the
  decoded temp file before either write; a refusal is a plain tool answer and nothing is written, and an inspector that errs refuses too, its message kept in the log. `expectedVersionId` is compared after the inspection, right before the write. Tests: `McpFileTransferToolsIT` (round trip, stale version, 10 MB, 413), `McpFileInspectorIT`.
- **Signed download links (`openfilz.download-tokens.*`)** — the claude.ai connector consumes
  neither resource links nor `resources/read`, and the bare download URL needs a bearer *header*
  a browser address bar can't supply. When enabled, `downloadDocument`'s URL carries a
  short-lived HS256 token (`?token=…`) so the human behind the conversation can just click it.
  `DownloadTokenService` mints it only after the role + access gates passed, bound to
  `{documentId, download audience, minter sub, exp}` (default TTL 300 s, hard-capped; off by
  default; refuses to run without a ≥32-byte secret — no padded fallback). Redemption:
  `DownloadTokenSecurityConfig` (chain order **-4**; matcher = feature on + the one download
  path + `token` param, all checked per request, so the toggle is runtime/native-safe with no
  sentinel) authenticates the request **as the minter** (`DownloadTokenAuthenticationToken`,
  `getName()` = email → audit attribution + extension layers re-check document access at click
  time = instant revocation). Every token failure is a uniform empty 404 — no oracle. Accepted
  residual risk (documented decision): whoever holds the URL within TTL gets that one document —
  the URL transits chat logs and browser history. Tests: `DownloadTokenServiceTest` (fail-closed
  matrix) + `McpProtocolIT.signedDownloadLinkServesTheDocument` (unauthenticated redemption,
  tamper → 404, token-on-wrong-document → 404, token-less path still 401).
- **Adding a contributor (or a tool to one) touches five suites, or CI fails on the one you forgot**
  (`EmbeddingAiToolsContributor`, run 34026036736, failed on the fourth): `McpProtocolIT` (expected set +
  `argumentsFor` case — the layer-2 trace must call the tool), `McpReadOnlyModeIT`, `McpWithChatModelIT`
  (the same expected set: it proves the surface is unchanged next to a `ChatModel`), the
  `openfilz.ai.chat.excluded-contributors` list of `AiRealLlmE2EIT` when the contributor opts into the
  chat, and the enterprise `McpNativeE2EIT` (`READ_ONLY_TOOLS` / `MUTATING_TOOLS` + `argumentsFor`).
  `grep -rl FilingAiToolsContributor src/test ../openfilz-enterprise/modules/*/src/test` lists them all.
- **Tests:** `McpRuntimeHintsTest` (hints), `McpProtocolIT` (read-write, full protocol),
  `McpReadOnlyModeIT` (default posture), `McpWithChatModelIT` (MCP + a real `ChatModel`),
  `DefaultAiToolRolePolicyTest` + `ToolRoleParityWithRestTest` + `McpRoleEnforcementIT` (roles),
  `DocumentAiToolsMcpIT` (the document tools against real storage and DB: resolution by partial
  name, the folder-scoped search, metadata/version round-trips, the download link),
  `DocumentAiToolsVisionIT` (`describeImage` per task and the PDF page-rendering path, against
  `AiTestConfig`'s mocked model), sharing `AbstractMcpIT`'s JSON-RPC client.
  `McpProtocolIT.everyAdvertisedToolIsCallable` deliberately drives *every* tool and asserts
  `isError == false` — it doubles as the trace driver for deriving native-image metadata.
- **The `spring.ai.model.*` selectors are registered per-suite, not in `AbstractMcpIT`.** A
  superclass `@DynamicPropertySource` registration **wins** over a subclass one, so a suite that
  "overrides" `spring.ai.model.chat` silently keeps the parent's value and tests nothing. Each
  suite calls `registerModelSelectors(registry, chat)` explicitly; `McpWithChatModelIT` asserts a
  `ChatModel` bean is really present so it can never go vacuous again.
- **Run them:** `-Dtest=none` also needs `-Dsurefire.failIfNoSpecifiedTests=false` on surefire
  3.5.3, or the build fails before failsafe starts.

### Release / publish CI
The TypeScript SDK (`@openfilz-sdk/typescript`) publishes to npm via **OIDC Trusted Publishing** (no `NPM_TOKEN`): the publish job needs `permissions: id-token: write` (plus `contents: write` / `packages: write`, since declaring permissions zeroes the rest), Node 26 LTS (whose **bundled** npm 11.21+ already satisfies OIDC auto-detection's npm ≥ 11.5.1 requirement), and no `_authToken` line in `.npmrc`.
- **Do NOT `npm install -g npm@latest` in the release workflow.** The self-upgrade currently ships a broken tree whose bundled `sigstore` is missing, so `npm publish` (which auto-enables provenance under OIDC) dies with `npm error Cannot find module 'sigstore'` … `libnpmpublish/lib/provenance.js` (npm/cli#9722). Rely on the pristine Node-bundled npm — it has `sigstore` intact and is already ≥ 11.5.1. Removed the upgrade step from `release-backend.yml` 2026-07-09. The npmjs Trusted Publisher config must match the repo + workflow **filename** exactly — renaming the release workflow file requires updating it on npmjs too. The C# SDK (`OpenFilz.Sdk`) publishes to NuGet via **Trusted Publishing** too: the `NuGet/login@v1` step (secret `NUGET_USER` = the nuget.org profile name `openfilz`) exchanges the job's OIDC token for a one-hour key passed to Perform Release as `NUGET_API_KEY`; the nuget.org policy names this repository, the workflow file name and the package (new versions only). Only the Python SDK (twine) still publishes with an API token.
- `npm publish` failing with **`E404 ... PUT ... Not found`** is misleading: a 404 on PUT during publish is npm's disguised "not authorized" — it almost always means an expired/invalid/under-scoped credential, NOT a missing package.

### Local Setup
```bash
cd deploy/docker-compose && docker-compose -f docker-compose.minio.yml up -d minio   # Start MinIO
cd deploy/docker-compose && make up-auth                                              # All dev services with auth
```

**Prerequisites:** Java 25+, Maven 3.x, Docker (for MinIO & integration tests)
