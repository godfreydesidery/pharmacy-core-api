# Module ports: the binding spec

Every module's public surface, shared by everyone who builds or calls a module. **Signatures here are binding**: implement them exactly as written (names, parameter order, record components), so that modules, application services, delivery and composition, written in parallel, compile together. To add something, add it to your own module and note it in your report. Never change another module's port.

Base package `tz.co.pharmacy`. Module `X` lives in `tz.co.pharmacy.modules.X` with these packages:

| Package | Visibility | Content |
|---|---|---|
| `X` (`package-info.java`) | — | `@ApplicationModule(displayName = "X")` |
| `X.ports.inbound` | `@NamedInterface("inbound")` | Service interfaces, commands, views (records), enums used in them |
| `X.ports.outbound` | `@NamedInterface("outbound")` | Interfaces the module needs from outside, implemented in composition |
| `X.events` | `@NamedInterface("events")` | Event records: `record Foo(EventMetadata metadata, …) implements DomainEvent` |
| `X.domain` | internal | JPA entities (extend `TenantEntity`, or `MutableEntity` for platform-scope rows) |
| `X.persistence` | internal | Spring Data repositories (`JpaRepository` + `JpaSpecificationExecutor`) |
| `X.application` | internal | `@Service` implementations of the inbound ports, `@Transactional` |

Rules:
- A module's Maven module depends on `pharmacy-platform` only. It never imports another module.
- Migrations go in `modules/X/src/main/resources/db/migration/X/V1__X_schema.sql`, in schema `X`. Every tenant table carries `tenant_uid`, the standard columns and the RLS policy (see `TenantEntity` javadoc). Use `grant ... to ${application_role}`. Use `text` for strings, `numeric(14,2)` for money, `numeric(5,2)` for percents, `integer` for quantities, `timestamptz` and `date`, `uuid` for uids. Unique constraints that are per tenant include `tenant_uid`.
- Hibernate runs with `ddl-auto: validate`, so the entity mapping must match the SQL exactly. Map enums with `@Enumerated(EnumType.STRING)` to `text` columns. Map child collections with `@OneToMany(mappedBy=…, cascade=ALL, orphanRemoval=true)` and `@ManyToOne(fetch=LAZY) @JoinColumn(name="…_id")`. Child rows are `TenantEntity` too.
- Use `Refusal.*` for every rule violation, with a stable snake_case `reason`. Use `Checks.*` for input validation. Use `Amounts.*` for money arithmetic.
- Money (Batch 9, STD-17): `Amounts.money(x)` rounds to the minor units of the pharmacy's base currency (ISO 4217: UGX 0, TZS 2), read once per transaction from the tenant registry; `Amounts.money(x, currency)` for an amount in a document's or tender's own currency (a USD purchase). One rounding mode, `Amounts.ROUNDING` (half-up), for amounts and conversions alike; rates and ratios keep 6 to 10 decimals until they become an amount.
- Edited resources (Batch 9, STD-10): the views of rows people edit (BranchView, SettingsView, RoleView, ProductView, PriceListView, CustomerView, SupplierView) implement `platform.kernel.Versioned` with a last component `long version` (the row's `@Version`; PlanCard has `Long version`, null for Normal Sale). A service flushes before building the view it returns from a change, so the view carries the new version. Delivery sends it as `ETag` and checks `If-Match` (`delivery.edge.Preconditions`).
- Paged lists newest first use `Keyset.page(repo, spec, query, mapper)`. Other orders use offset paging (`PageQuery.offset()`, `Page.offset(rows, query)`).
- Publish events with `DomainEventPublisher.publish("type.name", meta -> new Foo(meta, …))` inside the writing transaction.
- The current branch is `ExecutionContext.requireBranch()`. The current tenant is `ExecutionContext.requireTenant()` (or `TenantContext`). A report's branches are `ExecutionContext.reportBranches()`, where `null` means all.
- Document numbers come from `DocumentNumbers.format(prefix, digits)`, e.g. `format("INV-" + branchCode, 6)` gives `INV-HQ-000123`.
- Every service method that writes is `@Transactional`. Read methods are `@Transactional(readOnly = true)`.

Composition (`application/pharmacy-core/src/main/java/tz/co/pharmacy/platform/composition`):
- **Adapters.** `@Component class <Consumer><Provider>Adapter implements <consumer>.ports.outbound.Y` calls the provider's `ports.inbound`. The module that owns the outbound port writes the adapter.
- **Reactions.** `@Component class <Target>Reactions` with methods `@Async @TransactionalEventListener void on(SomeEvent e) { EventScopes.run(e.metadata(), "<service>", () -> target.port(...)); }`. Use one listener method per target module, so a failure in one does not hold the others. Every `@Async` method runs on the one bounded pool of `platform.config.AsyncExecution` (8 threads, a queue of 10,000). When the queue is full a reaction is refused, and its event is delivered again by the `event-resubmission` job. So an `@Async` method is always an AFTER_COMMIT `@TransactionalEventListener`, whose event the registry keeps. A delivery the job claimed (RESUBMITTED) or a listener started (PROCESSING) and that was then lost (the instance killed, the queue full) is marked FAILED by Spring Modulith's staleness monitor once 15 minutes old (`pharmacy.events.claim-stale-after`), and the next run delivers it again (QA-EVT-1; see docs/runbook/deployment.md, "Stuck internal events"). A listener may therefore run twice for one event: make it idempotent per event or per source document, as the journal (one entry per source), the read models (a processed-event marker), notices (a dedup key) and webhooks (one delivery per webhook and event) are.

Delivery (`delivery/src/main/java/tz/co/pharmacy/delivery/api/v1/<area>/`):
- `@RestController @RequestMapping("/api/v1/...")` classes.
- Every method is annotated `@Access(scope = AccessScope.X, permission = "...")` and returns `ApiResponse<T>` (`ApiResponse.ok(data, "…")`, or `ApiResponse.created(...)` with `@ResponseStatus(HttpStatus.CREATED)`).
- Request bodies are records in the handler file (or `<Area>Requests.java`) and are mapped to the module's commands. Responses are the module's views directly when they match the contract, otherwise a response record.
- Lists return `ApiResponse<Page<View>>`, with paging from `@RequestParam(required=false) String cursor, Integer limit` and `Pages.of(cursor, limit)`.
- `Page` is `{items, nextCursor, total, totalCapped}`. `total` is there only for a numbered page (`?page=`). A list paged by `Keyset.page` counts at most 10,001 rows: with more, `total` is 10,000 and `totalCapped` is true ("10,000+"). Lists with a count of their own (`Page.offset`, `Page.numbered`) give the exact total and `totalCapped: false`. `totalCapped` is null when there is no total (Batch 7, PERF-5).
- Exports (`Spreadsheet.all`) read the list by its cursor in pages of 500, never by page number, so they run no count. A uid-ordered list then pages by keyset.
- The JSON contract is `pharmacy-core-docs/contracts/api-v1.md`.

---

## tenancy (`tz.co.pharmacy.modules.tenancy`)

Tables: `tenancy.tenants` is a platform-scope registry with **no RLS**: `code` unique, `name`, `legal_name`, `country`, `currency`, `timezone`, `status`, `status_reason`. `tenancy.branches` (RLS) and `tenancy.settings` (RLS, one row per tenant).

```java
// ports.inbound
enum TenantStatus { ACTIVE, SUSPENDED }
record TenantView(UUID uid, String code, String name, String legalName, String country, String currency,
                  String timezone, TenantStatus status, String statusReason, int branchCount, Instant createdAt) {}
record BranchView(UUID uid, String code, String name, String address, String phone, String licenceNumber,
                  boolean headOffice, boolean active, Instant createdAt) {}
record BranchCommand(String code, String name, String address, String phone, String licenceNumber) {}
record RegisterTenantCommand(String code, String name, String legalName, String country, String currency,
                             String timezone, BranchCommand headOffice) {}
record SettingsView(String currency, String timezone, BigDecimal defaultTaxRatePercent, String invoicePrefix,
                    String receiptFooter, BigDecimal maxDiscountPercent, int expiryAlertDays, boolean lowStockAlerts) {}
record ChangeSettingsCommand(BigDecimal defaultTaxRatePercent, String invoicePrefix, String receiptFooter,
                             BigDecimal maxDiscountPercent, Integer expiryAlertDays, Boolean lowStockAlerts) {}
record PlatformCounts(long tenants, long activeTenants, long suspendedTenants) {}

interface TenantService {
  /** Platform scope. Writes the registry row, then (via TenantSwitch) the head office branch and default
      settings as the new tenant. Publishes tenant.registered. Refuses a duplicate code: 409 duplicate_code. */
  TenantView register(RegisterTenantCommand command);
  Optional<TenantView> find(UUID tenantUid);          // registry read, any scope
  Optional<String> baseCurrency(UUID tenantUid);      // registry read, any scope (money's minor units)
  Page<TenantView> list(String q, PageQuery query);   // platform scope; branchCount may be 0 when not in tenant scope
  TenantView suspend(UUID tenantUid, String reason);
  TenantView reactivate(UUID tenantUid);
  PlatformCounts counts();
}
interface BranchService {                                // current tenant (RLS)
  List<BranchView> list();
  Optional<BranchView> find(UUID branchUid);
  BranchView create(BranchCommand command);
  BranchView change(UUID branchUid, BranchCommand command, boolean active);
}
interface SettingsService {                              // current tenant
  SettingsView current();
  SettingsView change(ChangeSettingsCommand command);
}
// events
record TenantRegistered(EventMetadata metadata, UUID tenantUid, String code, String name) implements DomainEvent {}  // "tenant.registered"
```
Note: `register` runs at platform scope (no tenant). The `TenantRegistered` metadata must carry the new tenant: publish it inside the `TenantSwitch.within(...)` block.

VAT registration (Batch 9a, STD-2; tenancy V15):
```java
// ChangeSettingsCommand += Boolean vatRegistered, String tin, String vrn (null keeps, blank clears);
//   the fifteen-argument constructor stays. 422 invalid_tin (9 digits; dashes and spaces dropped, kept as digits),
//   invalid_vrn (8-15 of [0-9A-Z-], starting with a digit; upper-cased). Formats checked loosely: verify with TRA.
// SettingsView += boolean vatRegistered, String tin, String vrn. defaultTaxRatePercent is the standard VAT rate:
//   what a STANDARD product is sold at while the pharmacy is registered (new pharmacies: 18.00, registered).
// events: StandardVatRateChanged(metadata, BigDecimal ratePercent) "settings.standard_vat_rate_changed", published
//   when defaultTaxRatePercent changes; composition TaxReactions -> CatalogueService.applyStandardVatRate.
```

## access (`tz.co.pharmacy.modules.access`)

Tables:
- `access.users`: platform scope, **no RLS**. `email` unique in lower case, `name`, `password_hash` (Argon2id via spring-security-crypto `Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()`), `root_admin`, `active`, `last_sign_in_at`.
- `access.sessions`: no RLS. `token_hash` (SHA-256 hex), `user_uid`, `expires_at`, `revoked_at`.
- `access.roles` (RLS) plus `access.role_permissions(role_id, permission)`. Reading: the tenant's roles, the roles of the current user's own memberships elsewhere, and the role named on an invitation whose token the transaction names. Writing (insert, update) is the current tenant's only (access V18, ISO-7). The child's select policy is `exists (select 1 from access.roles r where r.id = role_id)`; its insert and delete policies also need `r.tenant_uid = platform.current_tenant_uid()`.
- `access.memberships`. Reading is `tenant_uid = platform.current_tenant_uid() or user_uid = platform.current_user_uid()`; insert and update are the current tenant's only. `access.membership_branches(membership_id, branch_uid)` follows the same split, through `access.memberships`.
- `access.session_pharmacies(session_uid, tenant_uid, entered_at)`: platform scope, no RLS, and **no privilege for the application role**. The application reaches it only through the SECURITY DEFINER functions `access.enter_pharmacy(session uuid, tenant uuid, at timestamptz)` (a live session only) and `access.entered_pharmacies(session_id bigint)` (ISO-11).

Tokens are `"pcs_" + base64url(32 random bytes)` and last 12 h (`pharmacy.access.session-hours`, default 12).

```java
// ports.inbound
record PermissionView(String code, String area, String description) {}
final class Permissions {   // the catalogue: constants + ALL list + TENANT_ALL (all but platform.manage) + presets per default role
  public static final String PLATFORM_MANAGE = "platform.manage"; /* … every code of contract §3 … */
  public static List<PermissionView> catalogue();
  public static Set<String> preset(String roleCode); // ADMIN, BRANCH_MANAGER, PHARMACIST, CASHIER, STORE_KEEPER, ACCOUNTANT
}
record UserView(UUID uid, String name, String email, boolean rootAdmin, boolean active, Instant lastSignInAt, Instant createdAt) {}
record Principal(UUID userUid, String name, String email, boolean rootAdmin) {}
record MembershipGrant(UUID membershipUid, UUID tenantUid, UUID roleUid, String roleCode, String roleName,
                       Set<String> permissions, boolean allBranches, Set<UUID> branchUids, boolean active) {}
record SignInResult(String token, Instant expiresAt, Principal principal) {}
record RoleView(UUID uid, String code, String name, String description, boolean system, List<String> permissions) {}
record RoleCommand(String code, String name, String description, List<String> permissions) {}
record MemberView(UUID membershipUid, UUID userUid, String name, String email, UUID roleUid, String roleCode, String roleName,
                  boolean allBranches, List<UUID> branchUids, boolean active, Instant lastSignInAt, Instant createdAt) {}
record AddMemberCommand(String name, String email, String password, UUID roleUid, boolean allBranches, List<UUID> branchUids) {}
record ChangeMemberCommand(UUID roleUid, boolean allBranches, List<UUID> branchUids, Boolean active /* null keeps it */, �) {}
record NewUserCommand(String name, String email, String password) {}

interface AuthenticationService {
  SignInResult signIn(String email, String password);   // 401 invalid_credentials; updates last_sign_in_at
  Optional<Principal> authenticate(String token);       // empty when unknown, expired, revoked, or user inactive
  void signOut(String token);
  void changePassword(UUID userUid, String currentPassword, String newPassword);
  /** The user's memberships in every tenant. Must be called OUTSIDE a transaction; it reads with
      TenantContext.callAsUser(userUid, ...). */
  List<MembershipGrant> memberships(UUID userUid);
}
interface MembershipResolver {
  /** The user's membership in the tenant (call with TenantContext set to the tenant and user), or empty. */
  Optional<MembershipGrant> resolve(UUID userUid, UUID tenantUid);
}
interface UserAdministration {                // current tenant unless stated
  Page<MemberView> members(String q, PageQuery query);
  MemberView addMember(AddMemberCommand command);   // new email: creates the user; existing: adds a membership (409 already_a_member)
  MemberView changeMember(UUID membershipUid, ChangeMemberCommand command);
  List<RoleView> roles();
  RoleView createRole(RoleCommand command);
  RoleView changeRole(UUID roleUid, RoleCommand command);   // a system role keeps its code and name
  /** Seeds the default system roles in the current tenant and makes the user (new or existing by email) its ADMIN. */
  MemberView seedTenant(NewUserCommand administrator);
  /** Active members plus invitations still open: the seats the plan's users cap counts (INT-6). */
  long seatsInUse();
  /** Names as this pharmacy may show them: a former member as it kept them when they left (ISO-6). */
  Map<String, String> displayNames(Collection<String> references);
  Map<UUID, String> displayNamesByUid(Collection<UUID> userUids);
  // platform scope
  List<UserView> rootAdmins();
  UserView createRootAdmin(NewUserCommand command);
  boolean anyRootAdmin();
  long userCount();
}
// ports.outbound
/** The plan's users cap (composition: tenancy Entitlements.requireRoomGiven). Access counts the seats
    in the transaction that takes one, under a per-pharmacy transaction-scoped advisory lock, so
    parallel requests cannot pass the cap: an invitation, a managed login, a member added or
    reactivated (members + open invitations + 1), and an invitation accepted (members + 1; an
    invitation a root administrator sent is never held back). 422 plan_limit_reached. */
interface UsersCap { void requireRoom(UUID tenantUid, long inUse, long adding); }

/** The one-time "Apply recommended roles" notice (owner, 23 Nov 2026). Current tenant. Decisions per
    Permissions.PRESETS_VERSION in access.role_preset_decisions. */
interface RolePresets {
  Recommendations recommendations();
  Recommendations apply();     // built-in roles := presets; audited; 409 last_admin; 403 permission_not_held
  Recommendations dismiss();   // keep the pharmacy's roles
  record Recommendations(String presetsVersion, boolean showNotice, boolean dismissed, String decision,
                         Instant decidedAt, String decidedBy, List<RoleChange> roles) {}
  record RoleChange(UUID roleUid, String code, String name, List<String> add, List<String> remove) {}
}
```

## onboarding (`tz.co.pharmacy.application.onboarding`, application service)

```java
record OnboardTenantCommand(RegisterTenantCommand tenant, NewUserCommand administrator) {}
interface TenantOnboarding { TenantView onboard(OnboardTenantCommand command); }
```
`onboard` is `@Transactional`. It calls `tenantService.register(...)`, then `tenantSwitch.within(uid, () -> userAdministration.seedTenant(admin))`.

## catalogue (`tz.co.pharmacy.modules.catalogue`)

```java
// ports.inbound
enum DosageForm { TABLET, CAPSULE, SYRUP, SUSPENSION, INJECTION, INHALER, CREAM, OINTMENT, GEL, DROPS, SACHET, SUPPOSITORY, DEVICE, OTHER }
enum Schedule { OTC, PRESCRIPTION, CONTROLLED }
enum Storage { ROOM_TEMPERATURE, COOL_DRY, REFRIGERATED }
record CategoryView(UUID uid, String name, String description, Instant createdAt) {}
record CategoryCommand(String name, String description) {}
record ManufacturerView(UUID uid, String name, String country, Instant createdAt) {}
record ManufacturerCommand(String name, String country) {}
record ProductCommand(String name, String genericName, String sku, String gtin, String atcCode, UUID categoryUid,
                      UUID manufacturerUid, DosageForm dosageForm, String strength, String packSize, Schedule schedule,
                      BigDecimal sellingPrice, BigDecimal costPrice, BigDecimal taxRatePercent, Integer reorderLevel, Storage storage) {}
record ProductView(UUID uid, String name, String genericName, String sku, String gtin, String atcCode,
                   UUID categoryUid, String categoryName, UUID manufacturerUid, String manufacturerName,
                   DosageForm dosageForm, String strength, String packSize, Schedule schedule,
                   BigDecimal sellingPrice, BigDecimal costPrice, BigDecimal taxRatePercent, int reorderLevel,
                   Storage storage, boolean active, long version, Instant createdAt) {}
record ProductFilter(String q, UUID categoryUid, Boolean active) {}

interface CatalogueService {
  List<CategoryView> categories();
  CategoryView createCategory(CategoryCommand c);
  CategoryView changeCategory(UUID uid, CategoryCommand c);
  List<ManufacturerView> manufacturers();
  ManufacturerView createManufacturer(ManufacturerCommand c);
  ManufacturerView changeManufacturer(UUID uid, ManufacturerCommand c);
  Page<ProductView> products(ProductFilter filter, PageQuery query);  // ordered by name (offset paging)
  Optional<ProductView> product(UUID productUid);
  List<ProductView> products(Collection<UUID> productUids);
  ProductView createProduct(ProductCommand c);                      // publishes product.changed; 409 duplicate_sku
  ProductView changeProduct(UUID uid, ProductCommand c, boolean active, long version); // 409 stale_version; publishes product.changed
}
// events
record ProductChanged(EventMetadata metadata, UUID productUid, String name, String genericName, String sku,
                      String dosageForm, String strength, UUID categoryUid, String categoryName,
                      int reorderLevel, BigDecimal sellingPrice, boolean active) implements DomainEvent {}  // "product.changed"
// PricingService (Batch 4): PricedLine += UUID promotionUid; savePromotion of an active promotion deeper than the
// pharmacy's maxDiscountPercent needs approval DEEP_PROMOTION (amount = percentOff); deletePromotion is replaced by
// PromotionView switchOffPromotion(UUID uid) (never deleted; V11 revokes delete from the application role).
// ports.outbound: PricingSettings { BigDecimal maxDiscountPercent(); }
```

Batch 9a (VAT categories, STD-2; catalogue V14):
```java
// ProductCommand += TaxCategory taxCategory (platform.kernel: STANDARD | ZERO_RATED | EXEMPT); the 23-argument
//   constructor stays (null). Null follows taxRatePercent: above 0 STANDARD, else EXEMPT. The stored rate is derived:
//   STANDARD -> PricingSettings.standardVatRatePercent() (the pharmacy's standard rate), ZERO_RATED / EXEMPT -> 0.
// ProductView += TaxCategory taxCategory; taxRatePercent = the rate it is sold at while the pharmacy is registered.
int applyStandardVatRate(BigDecimal ratePercent);  // every STANDARD product to the new standard rate
// ports.outbound: PricingSettings += default BigDecimal standardVatRatePercent() (composition: settings' rate).
// Imports and exports: a "VAT category" column (empty follows VAT %; a file without either keeps the product's).
```

Batch 4 (the owner's controls of 23 Nov 2026, FRD-6):
```java
// CatalogueService
//   changeProduct: a change of schedule needs approvals.require(SCHEDULE_CHANGE) (once per transaction,
//   so one approval covers a whole product import) and is audited as SCHEDULE_CHANGED (before/after).
List<ProductView> controlledRegisterProducts();   // CONTROLLED now or ever (products.ever_controlled, V12)
boolean everControlled(UUID productUid);
```

Batch 7 (PERF-11):
```java
// PricingService
List<PriceListView> priceLists();                 // the plans without items: items = null, itemCount = how many
Optional<PriceListView> priceList(UUID uid);      // one plan with every item
// PriceListView += int itemCount. savePriceList / importPriceList: no items named (null or empty) on a change
// keeps the plan's items. price(...) reads the plan's items of the priced products only.
```

QA round 2-3 of 5 Dec 2026 (deep prices, QA-PRICE-1 api#122, QA-PRICE-3 api#127):
```java
// PricingService: a plan price or rule, an import, a bulk update on a plan, one plan price and a branch price set
//   (new or lower) more than PricingSettings.maxDiscountPercent() below the product's Normal Sale price need
//   approvals.require(DEEP_PROMOTION, amount = how far below Normal in percent rounded up to the cent; reference =
//   the plan's name, or the product's name for a branch price). [6 Dec 2026: DEEP_PRICE, references name the
//   medicine and price: see "Owner's pricing decisions of 6 Dec 2026" below.]
// QA-PRICE-3, the other order: any save that RAISES a Normal Sale price (CatalogueService.changeProduct, the product
//   import, PricingService.bulk on Normal, setPrice(product, null, price)) so far that one of the product's fixed
//   prices in a switched-on plan (any quantity break) or one of its branch prices ends up more than maxDiscountPercent
//   below the new Normal needs DEEP_PROMOTION: amount = the deepest of those prices' percent below the new Normal;
//   reference = "<name> (<code>): Normal Sale <new price>" (name cut to 120 characters). One approval per save: a save
//   that raises several products (bulk, import) names the deepest one's reference (ties: the smallest code) + " and N
//   more", at the deepest percent. Lowering Normal, or a raise that leaves every such price within the maximum, needs
//   none. Plan rules and promotions are percentages of Normal and are not re-checked.
// CatalogueService (for an import): void approveChangesTogether();  // collect to the transaction's end
//                                   void requireChangesApproval();  // the approvals of those collected
//   (renamed from approveNormalPricesTogether / requireNormalPriceApproval by QA-IMP-2: they also collect class
//   changes.) Changes collected and not approved are asked for before commit (fails closed).
// Imports: an ImportProblem approval_required (or approval_invalid) also carries its "approval" (action, amount, reference,
//   branchUid, selfApproval; QA-IMP-1, absent on other problems) and the report lists it in "approvals"; send the file again with X-Approval.
```

QA round 4 of 5 Dec 2026 (QA-PRICE-5 api#135, QA-PRICE-6 api#136):
```java
// QA-PRICE-5: the two deep-price checks above read each other's prices, so for one product they run one after the other.
//   Every save that changes a Normal Sale price or a price judged against it first holds the product's row
//   (select ... from catalogue.products where uid in (...) order by uid FOR NO KEY UPDATE) until it commits, then
//   reads and checks: CatalogueService.changeProduct, PricingService.setPrice (Normal or plan cell), setBranchPrice,
//   savePriceList / importPriceList (a switched-on plan: its old and new items' products), bulk (applied: every
//   active product in scope; a preview holds nothing) and the product import (every product the file updates, once,
//   before the first row). Several products are taken in one order (uid, as the database sorts uuids, chunks of
//   1000), so two such saves cannot deadlock. A row lock, not an advisory lock: a bulk update of the whole catalogue
//   must not fill the lock table. It does not block reads, sales or rows that only refer to the product.
// CatalogueService: void holdPrices(Collection<UUID> productUids);   // hold until the transaction ends, stable order
// Importer.Batch (delivery): default void begin(List<P> plans);      // each saving transaction, before the first row
// QA-PRICE-6: rounding never turns a positive price into 0, and never moves a price against the change.
//   PricingService.bulk (roundTo null = 50, 0 = minor units): when the step would give 0 for a positive price, or end
//   a rise below the Normal price it starts from (a cut above it), the line keeps the unrounded price to the minor
//   units (20 + 10% to 50 -> 22.00, not 0 and not 50). Preview and update give the same lines.
//   BulkLine += String note: null (rounded to the step), NOT_ROUNDED_ZERO or NOT_ROUNDED_REVERSED.
//   A plan's rule and a promotion (price(...), planPrices RULE): a positive result never rounds to 0 at the minor
//   units; it is the smallest amount (0.01 TZS, 1 UGX). A price of 0 before it moves stays 0, and a 100% promotion
//   is exactly 0. Prices set explicitly (product form, plan or branch price, import) are not changed: 0 stays allowed.
```

## partners (`tz.co.pharmacy.modules.partners`)

```java
enum CustomerType { RETAIL, WHOLESALE, INSURANCE }
enum PaymentTerms { COD, NET_15, NET_30, NET_45, NET_60 }
record CustomerCommand(String name, String phone, String email, CustomerType type, String insuranceProvider,
                       String insuranceNumber, BigDecimal creditLimit, String address, Boolean active) {}
record CustomerView(UUID uid, String code, String name, String phone, String email, CustomerType type,
                    String insuranceProvider, String insuranceNumber, BigDecimal creditLimit, String address,
                    boolean active, Instant createdAt) {}
record SupplierCommand(String name, String contactPerson, String phone, String email, String tin,
                       PaymentTerms paymentTerms, String address, Boolean active) {}
record SupplierView(UUID uid, String code, String name, String contactPerson, String phone, String email, String tin,
                    PaymentTerms paymentTerms, String address, boolean active, Instant createdAt) {}
interface CustomerService {
  Page<CustomerView> search(String q, CustomerType type, PageQuery query);   // keyset
  Optional<CustomerView> find(UUID uid);
  CustomerView create(CustomerCommand c);   // code CUS-000001 via DocumentNumbers.format("CUS", 6)
  CustomerView change(UUID uid, CustomerCommand c);
  long count();
}
interface SupplierService {
  Page<SupplierView> search(String q, PageQuery query);
  Optional<SupplierView> find(UUID uid);
  SupplierView create(SupplierCommand c);   // SUP-000001
  SupplierView change(UUID uid, SupplierCommand c);
}
```

## inventory (`tz.co.pharmacy.modules.inventory`)

Tables:
- `inventory.products`: a local snapshot of catalogue products, unique `(tenant_uid, product_uid)`.
- `inventory.batches`: unique `(tenant_uid, product_uid, batch_number)`.
- `inventory.stock_levels`: unique `(tenant_uid, branch_uid, batch_id)`.
- `inventory.movements`: append-only (trigger `platform.refuse_change`, no update grant).
- `inventory.transfers` and `inventory.transfer_lines`.

FEFO allocation locks the branch's stock rows of the product with `@Lock(PESSIMISTIC_WRITE)`, earliest expiry first, and skips expired batches (`expiry_date < current_date`).

```java
// ports.inbound
enum MovementType { OPENING, RECEIPT, SALE, SALE_RETURN, ADJUSTMENT, TRANSFER_OUT, TRANSFER_IN }
enum AdjustmentReason { DAMAGE, THEFT_LOSS, COUNT_CORRECTION, EXPIRED_WRITE_OFF, SAMPLE, OTHER }
enum StockStatus { IN_STOCK, LOW_STOCK, OUT_OF_STOCK }
enum TransferStatus { IN_TRANSIT, RECEIVED }
record ProductSnapshot(UUID productUid, String name, String genericName, String sku, String dosageForm, String strength,
                       UUID categoryUid, String categoryName, int reorderLevel, BigDecimal sellingPrice, boolean active) {}
record ReceiveStockCommand(UUID productUid, String batchNumber, LocalDate expiryDate, int quantity, BigDecimal unitCost,
                           MovementType type /* OPENING or RECEIPT */, String reference) {}
record Allocation(UUID batchUid, String batchNumber, LocalDate expiryDate, int quantity, BigDecimal unitCost) {}
record AdjustStockCommand(UUID productUid, UUID batchUid, int quantityChange, AdjustmentReason reasonCode, String note) {}
record StockFilter(String q, StockStatus status, UUID categoryUid) {}
record StockItemView(UUID productUid, String productName, String genericName, String sku, String dosageForm, String strength,
                     String categoryName, int quantity, int reorderLevel, StockStatus status, LocalDate nearestExpiry,
                     int batchCount, BigDecimal sellingPrice, BigDecimal costValue) {}
record StockSummaryView(long products, long inStock, long lowStock, long outOfStock, long expiringSoon, long expired,
                        BigDecimal costValue, BigDecimal retailValue) {}
record BatchView(UUID uid, UUID productUid, String batchNumber, LocalDate expiryDate, int quantity, BigDecimal unitCost,
                 long daysLeft, boolean expired) {}
record ExpiringBatchView(UUID batchUid, UUID productUid, String productName, String batchNumber, LocalDate expiryDate,
                         long daysLeft, int quantity, BigDecimal costValue) {}
record MovementView(UUID uid, UUID productUid, String productName, UUID batchUid, String batchNumber, MovementType type,
                    int quantityChange, int balanceAfter, String reference, AdjustmentReason reasonCode, String note,
                    Instant createdAt, String createdBy) {}
record TransferLineCommand(UUID productUid, int quantity) {}
record TransferCommand(UUID toBranchUid, String note, List<TransferLineCommand> lines) {}
record TransferLineView(UUID productUid, String productName, UUID batchUid, String batchNumber, LocalDate expiryDate, int quantity) {}
record TransferView(UUID uid, String number, UUID fromBranchUid, String fromBranchName, UUID toBranchUid, String toBranchName,
                    TransferStatus status, String note, List<TransferLineView> lines, Instant createdAt, Instant receivedAt) {}

interface ProductSnapshots { void upsert(ProductSnapshot snapshot); }   // composition calls it on product.changed
interface StockService {                                  // current branch = ExecutionContext.requireBranch()
  void receive(ReceiveStockCommand command);              // creates the batch if new; records a movement; ensures the snapshot via ports.outbound.ProductCatalogue
  MovementView openingStock(ReceiveStockCommand command); // type OPENING
  /** FEFO at the current branch; 422 insufficient_stock (field null) when short; never an expired batch. Records SALE movements with reference. */
  List<Allocation> allocate(UUID productUid, int quantity, String reference);
  void restore(UUID batchUid, int quantity, String reference);   // SALE_RETURN at the current branch
  MovementView adjust(AdjustStockCommand command);         // 422 insufficient_stock if it would go below 0; publishes stock.adjusted
  void lockProducts(Collection<UUID> productUids);         // the per-product locks allocate takes, all at once in uid order (until the tx ends)
  TransferView dispatch(TransferCommand command);          // from the current branch, FEFO; 422 same_branch
  TransferView receiveTransfer(UUID transferUid);          // current branch must be the destination: 403 not_destination
}
interface StockQueries {
  Page<StockItemView> stock(StockFilter filter, PageQuery query);            // current branch, by product name (offset); reads inventory.product_stock
  StockSummaryView summary(Set<UUID> branchUids /* null = all */, int expiryAlertDays);   // product figures from inventory.product_stock
  List<BatchView> batches(UUID productUid);                                  // current branch, quantity > 0
  Page<ExpiringBatchView> expiring(Set<UUID> branchUids, int withinDays, PageQuery query);  // earliest first (offset)
  Page<MovementView> movements(UUID productUid, MovementType type, PageQuery query);         // current branch, keyset
  Map<UUID, Integer> onHand(Collection<UUID> productUids);                   // current branch
  Page<TransferView> transfers(String direction /* OUTGOING|INCOMING|null */, PageQuery query);
}
// ports.outbound
interface ProductCatalogue { Optional<ProductSnapshot> product(UUID productUid); }   // adapter → CatalogueService.product
interface BranchNames { String name(UUID branchUid); }                              // adapter → BranchService.find
// events
record StockAdjusted(EventMetadata metadata, UUID productUid, String productName, UUID batchUid, int quantityChange,
                     String reasonCode, int balanceAfter) implements DomainEvent {}   // "stock.adjusted"
record StockLow(EventMetadata metadata, UUID productUid, String productName, int quantity, int reorderLevel)
    implements DomainEvent {}   // "stock.low", published by allocate/adjust when a product drops to or below its reorder level
```

Batch 4 (the owner's stock controls of 23 Nov 2026, FRD-2, 5, 11, 12, 15):
```java
// StockService
//   adjust: every adjustment, reduction or increase (QA-STOCK-1), needs a note (422 note_required)
//     and approvals: CONTROLLED_WRITE_OFF for a controlled medicine (always), else STOCK_WRITE_OFF
//     above the limit, at the batch's cost; a loss reason (DAMAGE, THEFT_LOSS, EXPIRED_WRITE_OFF)
//     on an increase is 422 invalid_reason_code.
//   openingStock: LATE_OPENING_STOCK (always) once the branch has a SALE, RECEIPT or TRANSFER_IN
//     movement (once per transaction for an import); 422 batch_cost_differs into a batch held at
//     another cost (never averaged).
TransferView receiveTransfer(UUID transferUid, ReceiveTransferCommand command); // receiveTransfer(uid) = in full
//   422 receiver_is_sender (root exempt); per-line receivedQuantity; what is short comes back on the
//   sender's books (TRANSFER_OUT +n, reference "TRF-… SHORT") and is written off there (THEFT_LOSS)
//   through adjust, so stock.adjusted posts the loss against the sending branch; note required;
//   TRANSFER_SHORTFALL above the limit, CONTROLLED_WRITE_OFF for a controlled medicine.
record ReceiveTransferCommand(String note, List<ReceivedLine> lines) {
  record ReceivedLine(UUID batchUid, UUID productUid, Integer receivedQuantity, List<String> serialNumbers) {} }
// TransferView + dispatchedBy, receivedBy, daysInTransit; TransferLineView + receivedQuantity
// StockQueries
Page<TransferView> overdueTransfers(String direction, int days, PageQuery query); // IN_TRANSIT > days; 422 invalid_days
// StockCounts: views of an OPEN count are blind (expected, variance, varianceValue, lossValue null;
//   blind = true); review(uid) shows them; post needs one approval: STOCK_WRITE_OFF when the count's
//   losses, or its gains, at cost are above the limit (each on its own, never netted),
//   CONTROLLED_WRITE_OFF when any controlled medicine is short or over (QA-STOCK-1); with gains the
//   reference names the losses and gains, so a losses-only approval does not cover them.
StockCountView review(UUID uid);
// Destructions: note required; approved as a write-off for its total; the approving manager is the
//   witness (DestructionView.witnessName, witnessApproved, approvedByUid, typedWitnessName).
// Transformations: the recipe is followed exactly (no_recipe, recipe_mismatch, inputs_below_formula);
//   422 schedule_downgrade when a prescription or controlled input makes a product of a lower class.
// ports.outbound
interface ProductCatalogue { … String schedule(UUID productUid); }           // adapter → CatalogueService.product
interface Recipes { Optional<PackLink> packOf(UUID unit); List<PackLink> linksOfPack(UUID pack);
                    List<Ingredient> formula(UUID product); }                  // adapter → PackagingService
```

## purchasing (`tz.co.pharmacy.modules.purchasing`)

```java
enum PurchaseOrderStatus { ORDERED, PARTIALLY_RECEIVED, RECEIVED, CANCELLED }
record OrderLineCommand(UUID productUid, int quantity, BigDecimal unitCost) {}
record CreatePurchaseOrderCommand(UUID supplierUid, LocalDate expectedDate, String note, List<OrderLineCommand> lines) {}
record PurchaseOrderLineView(UUID uid, UUID productUid, String productName, int quantity, int receivedQuantity, BigDecimal unitCost, BigDecimal lineTotal, String packSize) {}
record PurchaseOrderView(UUID uid, String number, UUID branchUid, UUID supplierUid, String supplierName, PurchaseOrderStatus status,
                         LocalDate expectedDate, String note, BigDecimal total, List<PurchaseOrderLineView> lines, Instant createdAt, String createdBy,
                         String currency, BigDecimal exchangeRate, BigDecimal baseTotal, String createdByName) {}
record ReceiptLineCommand(UUID productUid, String batchNumber, LocalDate expiryDate, int quantity, BigDecimal unitCost) {}
record RecordReceiptCommand(UUID purchaseOrderUid, UUID supplierUid, String supplierInvoiceNumber, String note, List<ReceiptLineCommand> lines) {}
record ReceiptLineView(UUID productUid, String productName, String batchNumber, LocalDate expiryDate, int quantity, BigDecimal unitCost, BigDecimal lineTotal) {}
record GoodsReceiptView(UUID uid, String number, UUID branchUid, UUID purchaseOrderUid, String purchaseOrderNumber, UUID supplierUid,
                        String supplierName, String supplierInvoiceNumber, String note, BigDecimal total, List<ReceiptLineView> lines,
                        Instant createdAt, String createdBy) {}
interface PurchaseOrderService {     // current branch
  PurchaseOrderView create(CreatePurchaseOrderCommand c);   // number PO-<branchCode>-000001 (branch code via ports.outbound.PurchasingDirectory)
  PurchaseOrderView cancel(UUID uid, String reason);        // 422 not_cancellable unless ORDERED
  Optional<PurchaseOrderView> find(UUID uid);
  Page<PurchaseOrderView> list(PurchaseOrderStatus status, UUID supplierUid, boolean awaitingGoods, String text, boolean recent, LocalDate from, LocalDate to, PageQuery query);   // awaitingGoods: ORDERED or PARTIALLY_RECEIVED; text: part of the number or supplier name
}
interface GoodsReceiptService {      // current branch
  GoodsReceiptView record(RecordReceiptCommand c);   // validates the PO (same branch and supplier, not CANCELLED/RECEIVED, quantity ≤ outstanding: 422 over_receipt); updates the PO; GRN-<branchCode>-000001; publishes goods.received
  Optional<GoodsReceiptView> find(UUID uid);
  Page<GoodsReceiptView> list(UUID supplierUid, boolean recent, LocalDate from, LocalDate to, PageQuery query);
  BigDecimal purchasesTotal(Set<UUID> branchUids, LocalDate from, LocalDate to);   // by receipt date (UTC)
}
// ports.outbound
interface PurchasingDirectory { String supplierName(UUID supplierUid); /* 422 supplier_not_found */
                                String productName(UUID productUid);   /* 422 product_not_found */
                                String branchCode(UUID branchUid); }
// events
record GoodsReceived(EventMetadata metadata, UUID receiptUid, String number, UUID branchUid, UUID supplierUid, String supplierName,
                     BigDecimal total, List<Line> lines) implements DomainEvent {   // "goods.received"
  public record Line(UUID productUid, String productName, int quantity, BigDecimal unitCost) {}
}
```

Batch 9a (input VAT, STD-2; purchasing V7):
```java
// RecordReceiptCommand += BigDecimal vatAmount: the invoice's VAT, in the receipt currency, on top of the lines
//   (whose costs exclude it). total = lines + VAT (what is owed); baseTotal = base(lines) + base(VAT), each rounded
//   once, so the stock's base value is unchanged by VAT. 422 vat_not_registered when the pharmacy is not registered
//   (its VAT belongs in the unit costs). The seven-argument constructor stays (no VAT).
// GoodsReceiptView += BigDecimal vatTotal, baseVatTotal. GoodsReceived += BigDecimal vatTotal, baseVatTotal (null
//   in older events: none). purchasesTotal (and the reporting purchase fact) exclude the input VAT.
// ports.outbound: PurchasingDirectory += default boolean vatRegistered().
// Not yet: a supplier return does not reverse the input VAT of the goods sent back (a debit note); verify.
```

Everyday lists, history and supplier price lists (owner, 27 Dec 2026; purchasing V13 supplier_prices):
```java
// PurchaseOrderService.list / GoodsReceiptService.list: recent = the everyday list. Orders: without CANCELLED, and
//   without RECEIVED ones whose last goods came in over 12 hours ago. Receipts: the last 12 hours. A filter only:
//   nothing is deleted. from, to: the pharmacy's own whole days (created_at); 422 invalid_period.
// GoodsReceiptView += String createdByName; ReceiptLineView += Integer orderedQuantity (both null on a list)
record SupplierPriceView(UUID uid, UUID supplierUid, UUID productUid, String productName, String sku, String packSize,
                         BigDecimal unitCost, Instant updatedAt, String updatedBy) {}
interface SupplierPrices {          // the current pharmacy; one price per supplier and product, in the base currency
  Page<SupplierPriceView> list(UUID supplierUid, String text, Collection<UUID> productUids, PageQuery query);
  SupplierPriceView set(UUID supplierUid, UUID productUid, BigDecimal unitCost);   // audited: SUPPLIER_PRICE_CHANGED
  void remove(UUID supplierUid, UUID productUid);                                  // audited: SUPPLIER_PRICE_REMOVED
}
// GET /suppliers/{uid}/prices (purchasing.view), PUT and DELETE /suppliers/{uid}/prices/{productUid} (purchasing.manage)
// ReorderSuggestions: a product's cost is its supplier's listed price, else its last goods' cost, else its cost price.
```

## receiving (`tz.co.pharmacy.application.receiving`, application service)

```java
interface Receiving { GoodsReceiptView receive(RecordReceiptCommand command); }
```
`receive` is `@Transactional`. It calls `goodsReceiptService.record(c)`, then `stockService.receive(new ReceiveStockCommand(..., MovementType.RECEIPT, receipt.number()))` for each line.

## sales (`tz.co.pharmacy.modules.sales`)

```java
enum PaymentMethod { CASH, CARD, MOBILE_MONEY, INSURANCE, CREDIT }
enum SaleStatus { COMPLETED, PARTIALLY_RETURNED, RETURNED }
record PrescriptionDetails(String prescriberName, String prescriberRegistration, String reference, String patientName) {}
record PaymentCommand(PaymentMethod method, BigDecimal amount, String reference) {}
/** One priced line per batch allocation; checkout builds them. */
record SaleLineCommand(UUID productUid, String productName, boolean prescriptionRequired, UUID batchUid, String batchNumber,
                       LocalDate expiryDate, int quantity, BigDecimal unitPrice, BigDecimal unitCost, BigDecimal taxRatePercent) {}
record RecordSaleCommand(String number, String idempotencyKey, UUID customerUid, String customerName, BigDecimal discountPercent,
                         List<SaleLineCommand> lines, List<PaymentCommand> payments, PrescriptionDetails prescription) {}
record SaleLineView(UUID uid, UUID productUid, String productName, UUID batchUid, String batchNumber, LocalDate expiryDate,
                    int quantity, int returnedQuantity, BigDecimal unitPrice, BigDecimal discount, BigDecimal tax, BigDecimal lineTotal) {}
record PaymentView(PaymentMethod method, BigDecimal amount, String reference) {}
record SaleView(UUID uid, String number, UUID branchUid, String branchName, UUID customerUid, String customerName, SaleStatus status,
                BigDecimal discountPercent, BigDecimal subtotal, BigDecimal discountTotal, BigDecimal taxTotal, BigDecimal total,
                BigDecimal paidTotal, BigDecimal changeDue, List<SaleLineView> lines, List<PaymentView> payments,
                PrescriptionDetails prescription, String fiscalReference, String cashierName, Instant createdAt) {}
record SaleSummaryView(UUID uid, String number, String customerName, int itemCount, BigDecimal total, BigDecimal paidTotal,
                       List<PaymentMethod> paymentMethods, SaleStatus status, String cashierName, Instant createdAt) {}
record SaleFilter(String q, SaleStatus status, LocalDate from, LocalDate to) {}
record ReturnLineCommand(UUID saleLineUid, int quantity) {}
record RecordReturnCommand(UUID saleUid, String reason, PaymentMethod refundMethod, List<ReturnLineCommand> lines) {}
record SaleReturnLineView(UUID saleLineUid, UUID productUid, String productName, UUID batchUid, String batchNumber, int quantity, BigDecimal refund) {}
record SaleReturnView(UUID uid, String number, UUID saleUid, String saleNumber, String reason, PaymentMethod refundMethod,
                      BigDecimal refundTotal, /* foreign refund fields */ List<SaleReturnLineView> lines, Instant createdAt,
                      String createdBy, List<SaleRefundView> refunds) {}
record SaleRefundView(PaymentMethod method, BigDecimal amount, String reference) {}  // one share of the refund
// PaymentCommand also carries BigDecimal authorizedAmount (checkout only: a confirmed push payment whose excess
// went on account is verified for the confirmed amount; null = amount).

interface SaleService {            // current branch for writes and lists
  String nextSaleNumber();         // "<invoicePrefix>-<branchCode>-000123" (prefix and branch code via ports.outbound.SalesSettings)
  Optional<SaleView> findByIdempotencyKey(String key);
  /** Totals: per line gross = unitPrice*qty, discount = gross*discountPercent%, tax = (gross-discount)*taxRate%,
      lineTotal = gross-discount+tax. Refuses: 422 prescription_required (any prescriptionRequired line without
      prescription), 422 discount_not_allowed (discount>0 without ExecutionContext.permits("sales.discount") or above
      maxDiscountPercent), 422 customer_required (CREDIT/INSURANCE without customer), 422 payment_short
      (sum(payments) < total). changeDue = paid - total (cash only). Calls ports.outbound.PaymentAuthorizations for every
      non-cash payment and ports.outbound.FiscalReceipts after saving. Publishes sale.completed. */
  SaleView record(RecordSaleCommand command);
  Optional<SaleView> find(UUID uid);
  Page<SaleSummaryView> list(SaleFilter filter, PageQuery query);   // keyset
  List<SaleSummaryView> recent(Set<UUID> branchUids, int limit);
  /** 422 return_exceeds_sold; updates returnedQuantity and status; SRN-<branchCode>-000001; publishes sale.returned.
      The refund goes back the way the sale was paid (domain.RefundSplit, cumulative per tender, the last return of a
      sale takes exactly what is left): cash share in cash, MOBILE_MONEY/CARD/BANK_TRANSFER/CHEQUE by that method,
      CREDIT/ACCOUNT_CREDIT to the customer's account, VOUCHER back onto the voucher, INSURANCE off the claim.
      refundMethod is optional; when named it must be a way the sale was paid other than INSURANCE (CREDIT and
      ACCOUNT_CREDIT both mean the account, never for a walk-in): 422 refund_method_not_allowed. A line's last units
      refund lineTotal − already refunded (and the same for tax). */
  SaleReturnView recordReturn(RecordReturnCommand command);
  Page<SaleReturnView> returns(PageQuery query);
}
// ports.outbound
interface SalesSettings { String invoicePrefix(); BigDecimal maxDiscountPercent(); String branchCode(UUID branchUid); String branchName(UUID branchUid); }
interface PaymentAuthorizations { /** Integration point for M-Pesa, card terminals and insurers; the default adapter approves with the given reference. */
  PaymentAuthorization authorize(PaymentMethod method, BigDecimal amount, String reference, String saleNumber);
  record PaymentAuthorization(boolean approved, String reference, String declineReason) {} }  // declined → 422 payment_declined
interface FiscalReceipts { /** Integration point for the tax authority (e.g. TRA VFD); the default adapter returns empty. */
  Optional<String> issue(String saleNumber, BigDecimal total, BigDecimal taxTotal); }
// events
record SaleCompleted(EventMetadata metadata, UUID saleUid, String number, UUID branchUid, UUID customerUid, BigDecimal subtotal,
                     BigDecimal discountTotal, BigDecimal taxTotal, BigDecimal total, BigDecimal changeDue,
                     List<Line> lines, List<Payment> payments) implements DomainEvent {      // "sale.completed"
  public record Line(UUID productUid, String productName, int quantity, BigDecimal net, BigDecimal tax, BigDecimal cost) {}
  public record Payment(String method, BigDecimal amount) {}
}
record SaleReturned(EventMetadata metadata, UUID returnUid, String number, UUID saleUid, UUID branchUid, String refundMethod,
                    BigDecimal refundTotal, List<SaleCompleted.Line> lines, /* foreign refund fields */
                    List<Refund> refunds) implements DomainEvent {   // "sale.returned"
  public record Refund(String method, BigDecimal amount) {}  // null refunds (older events): refundMethod took it all
}
// The ledger posts one return entry per refund method (the first keyed by returnUid, the others by
// nameUUIDFromBytes(returnUid + "/" + method)).
```

**Owner's controls (Batch 4, 23 Nov 2026).** Added to the above:
```java
enum ReturnDisposition { SHELF, DAMAGED, QUARANTINE }
record ReturnLineCommand(UUID saleLineUid, int quantity, List<String> serialNumbers, ReturnDisposition disposition) {}
// SaleLineCommand += String schedule, UUID promotionUid, String promotionName (the class at the moment of sale and the
//   promotion that priced the line); SaleLineView += the same three.
// RecordSaleCommand += String pricePlanSource (CUSTOMER | CHOSEN | null); SaleView += pricePlanSource.
// SaleReturnLineView += UUID uid, ReturnDisposition disposition, int heldQuantity, ReturnDisposition releasedOutcome,
//   Instant releasedAt, String releasedBy.
interface SaleService {
  /** record: 409 shift_required (setting requireOpenShift, the caller has no open shift here); a discount above
      maxDiscountPercent needs approval DEEP_DISCOUNT (amount = the percent), still with sales.discount. */
  /** recordReturn: 409 shift_required; 422 restock_not_allowed (PRESCRIPTION/CONTROLLED, by the line's schedule, else the
      product's class now, to SHELF); disposition null = SHELF for OTC, QUARANTINE otherwise (heldQuantity = quantity);
      after returnWindowDays (local calendar) approval LATE_RETURN (amount = refundTotal), else REFUND above the limit. */
  ReleasedLine releaseReturnLine(UUID returnUid, UUID lineUid, ReturnDisposition outcome);  // SHELF | DAMAGED, whole line
  record ReleasedLine(SaleReturnView saleReturn, UUID productUid, UUID batchUid, int quantity, List<String> serialNumbers,
                      String reference /* "<return number>/Q<n>" */, ReturnDisposition outcome) {}
  List<SaleReturnView> heldReturns();   // the branch's returns with units in quarantine
}
// Shifts.close: |counted − expected| above the approval limit needs SHIFT_VARIANCE. Vouchers.issue: 409 shift_required.
// ports.outbound: SalesSettings += int returnWindowDays(), boolean requireOpenShift();
//   SalesProducts { Map<UUID, String> schedules(Collection<UUID> productUids); }   (catalogue, for lines sold before V12)
// events: SaleReturned += BigDecimal heldCost (cost of the units held in quarantine: the ledger books cost − heldCost
//   back to 1200); new SaleReturnReleased(metadata, returnUid, lineUid, number, branchUid, productUid, productName,
//   quantity, cost, outcome, reference) "sale.return_released": the ledger posts Dr 1200 / Cr 5000 cost, keyed by lineUid.
```

**Checkout performance (Batch 7, PERF-1).** Added to the above:
```java
// SaleService
void preparePayments(List<PaymentCommand> payments);  // outside any transaction: asks the providers about
                                                       // push requests still pending; 422 payment_declined
void fiscalise(UUID saleUid);   // after commit: lease (sales.fiscal_claimed_until, 2 min), fiscal port with no
                                // transaction open, then the reference; a failure is thrown (the outbox retries)
// record no longer calls FiscalReceipts: the sale is saved with fiscalDue = FiscalReceipts.enabled().
// SaleView += boolean fiscalDue.
// ports.outbound: PaymentAuthorizations += default Optional<String> prepare(method, channel, reference);
//   FiscalReceipts += default boolean enabled() (NoFiscalReceipts: false).
// composition: FiscalReactions (sale.completed -> fiscalise), only with a fiscal provider other than none.
// SaleLine and SalePayment are @AuditIgnore (PERF-7).
```

**Fiscal documents and VAT (Batch 9a, STD-1, STD-2; sales V16).** Replaces the Batch 7 lease on the sale:
```java
// sales.fiscal_documents: RECEIPT | CREDIT_NOTE | Z_REPORT, PENDING -> ISSUED | FAILED, the provider's receipt number,
//   verification code, QR payload, the branch's global and daily counters (sales.fiscal_counters, one upsert when a
//   document is first sent, kept for every retry), issued_at, attempts, last_error, a 2-minute lease (claimed_until).
//   A RECEIPT is written PENDING in the sale's transaction (one insert, only with a fiscal provider on); a CREDIT_NOTE
//   in the return's, when its sale has a receipt. Every later change is SQL of its own (FiscalDocumentRepository).
// sales.sales.fiscal_status, sales.sale_returns.fiscal_status / fiscal_reference: the document's status beside it.
//   sales.sales.fiscal_reference stays, filled from the receipt's number; fiscal_due stays (true until ISSUED).
void fiscalise(UUID saleUid);   // the receipt: lease, counters, port with no transaction open, then the answer
interface FiscalDocuments {
  boolean enabled();
  void fiscaliseReturn(UUID returnUid);            // the credit note; waits (throws) until the sale's receipt is ISSUED
  FiscalDocumentView retry(UUID documentUid);      // FAILED (or PENDING) -> sent now; 404 fiscal_document_not_found,
                                                   // 409 fiscal_document_issued, 422 fiscal_not_enabled
  List<FiscalDocumentView> ofSale(UUID saleUid);   // receipt, then credit notes (current branch)
  FiscalDocumentView closeDay(UUID branchUid, LocalDate day);   // the branch's Z report of its local day (default
                                                   // today): closes every ISSUED receipt / credit note of that day or
                                                   // before not yet in a Z; once per branch and day; 422 invalid_day
  List<BranchDay> daysToClose(UUID branchUid);     // past days with documents no Z closed (the job's work)
  int resend(Duration olderThan, int limit);       // PENDING documents whose lease is free (the job)
  Page<FiscalDocumentView> zReports(UUID branchUid, PageQuery query);
}
record FiscalDocumentView(UUID uid, FiscalDocumentKind kind, FiscalStatus status, String provider, UUID branchUid,
    UUID sourceUid, String sourceNumber, UUID saleUid, LocalDate businessDate, String sellerTin, String sellerVrn,
    BigDecimal total, BigDecimal taxTotal, String receiptNumber, String verificationCode, String qrPayload,
    Long globalCounter, Integer dailyCounter, Instant issuedAt, int attempts, String lastError, Instant createdAt,
    ZFigures z /* Z reports: receipts, credit notes, their totals and tax, net per VAT category */) {}
// SaleView += FiscalStatus fiscalStatus, List<FiscalDocumentView> fiscalDocuments (read with the sale; empty in lists).
// SaleSummaryView += FiscalStatus fiscalStatus. SaleReturnView += FiscalStatus fiscalStatus, String fiscalReference.
// SaleLineView += TaxCategory taxCategory, BigDecimal taxRatePercent. SaleLineCommand += TaxCategory taxCategory
//   (sales.sale_lines.tax_category; null on older lines: the rate implies it).
// SalesReports += List<VatCategoryLine> vatByCategory(LocalDate from, LocalDate to, ZoneId zone): per category the
//   net and VAT of the sales and returns, every branch (the VAT report's split).
// ports.outbound:
interface FiscalReceipts { FiscalAnswer issue(FiscalRequest request);   // throws: not answered (PENDING, retried)
                           default boolean enabled(); default String provider(); }
record FiscalRequest(UUID documentUid /* idempotency key */, FiscalDocumentKind kind, String number, UUID branchUid,
    String branchCode, LocalDate businessDate, Instant occurredAt, Seller seller /* name, TIN, VRN, vatRegistered */,
    String customerName, List<Line> lines /* description, qty, unit price, discount, TaxCategory, rate, net, tax,
    total */, List<Payment> payments /* method, base amount; change off the cash */, Totals totals /* net, tax, total,
    net per category */, long globalCounter, Integer dailyCounter, String originalReceiptNumber, ZReport z) {}
record FiscalAnswer(boolean issued, String receiptNumber, String verificationCode, String qrPayload, String refusal) {}
//   SalesSettings += default Seller seller() (legal name, vatRegistered, TIN, VRN).
// composition: NoFiscalReceipts (none, the default), SimulatedFiscalReceipts (simulator: sim, local, test profiles only;
//   deterministic numbers SIM-<branch>-R<GC>, -C<GC>, -Z<yyyymmdd>; TIN 000000000 refused), SimulatedFiscalReceiptsRefused
//   (stops the start elsewhere); FiscalReactions += sale.returned -> fiscaliseReturn; FiscalSchedule
//   ("fiscal-documents", every 15 minutes, SingleRunner, recorded in platform.job_runs): resend, then close past days.
// A real TRA VFD adapter: implement FiscalReceipts with TRA's specification, enabled by its own provider value.
```

**The till's server side (Batch 8, WEB-2, WEB-9).** Added to the above:
```java
// SaleService
Optional<SaleView> claimIdempotencyKey(String key, String requestFingerprint);
    // as claimIdempotencyKey(key); a sale made under the key from another request (its fingerprint differs):
    // 422 idempotency_key_reused, members saleUid, saleNumber. A sale kept no fingerprint before: answers as before.
// RecordSaleCommand += String requestFingerprint (sales.sales.request_fingerprint, sales V15); old constructor: null.
// SaleFilter += String idempotencyKey (GET /sales?idempotencyKey=: the one sale made with it, or an empty page).
// ports.outbound: PaymentAuthorizations += default authorize(method, channel, amount, reference, saleNumber,
//   String saleKey) -> the five-argument form; record() calls it with the sale's idempotency key.
```

## checkout (`tz.co.pharmacy.application.checkout`, application service)

```java
record CheckoutLine(UUID productUid, int quantity) {}
record CheckoutCommand(String idempotencyKey, UUID customerUid, BigDecimal discountPercent, List<CheckoutLine> lines,
                       List<PaymentCommand> payments, PrescriptionDetails prescription) {}
record SellableProduct(UUID productUid, String name, String genericName, String sku, String gtin, DosageForm dosageForm,
                       String strength, UUID categoryUid, String categoryName, Schedule schedule, BigDecimal sellingPrice,
                       BigDecimal taxRatePercent, int quantityOnHand) {}
interface Checkout {
  SaleView checkout(CheckoutCommand command);          // @Transactional; an existing idempotencyKey returns that sale
  SaleReturnView returnSale(RecordReturnCommand command); // sales.recordReturn, then per line: SHELF restore;
                                                          // DAMAGED restore + adjust(DAMAGE); QUARANTINE nothing
  SaleReturnView releaseReturnLine(UUID returnUid, UUID lineUid, ReturnDisposition outcome); // restore (+ DAMAGE)
  Page<SellableProduct> sellable(String q, UUID categoryUid, PageQuery query);  // catalogue.products(active) + inventory.onHand
  List<SellableProduct> sellable(Collection<UUID> productUids);  // Batch 8: the active ones, in the order asked;
                                                                // at most 100 (422 too_many_uids, member max)
  /** Priced exactly as checkout prices the sale (plan, branch prices, promotions, breaks); 422 member_not_of_customer. */
  CoverageQuote coverageQuote(UUID memberUid, List<CheckoutLine> lines, String preauthNumber,
                              UUID customerUid, String pricePlan, BigDecimal discountPercent);
}
```
`checkout` does the following:
1. Validates the lines (`Checks.notEmpty`, quantity > 0; 422 `product_not_found` / `product_inactive`).
2. Refuses a `memberUid` not of the customer (422 `member_not_of_customer`), prices the cart, then takes every
   product's stock lock (lines and their pack products) in uid order with `stockService.lockProducts(...)`,
   so tills selling the same products in another order queue instead of deadlocking. A lock lost anyway
   (deadlock 40P01, lock timeout, serialization failure) is 409 `busy_try_again` with `Retry-After`.
   Then takes the number from `saleService.nextSaleNumber()`.
3. Runs `stockService.allocate(product, qty, number)` for each line.
4. Builds one `SaleLineCommand` per allocation (prices from the catalogue, tax rate = the product's, `prescriptionRequired` = schedule != OTC).
5. Takes the customer name from `CustomerService.find` (422 `customer_not_found`).
6. Calls `saleService.record(...)`.

## finance (`tz.co.pharmacy.modules.finance`)

```java
enum AccountType { ASSET, LIABILITY, EQUITY, REVENUE, EXPENSE }
enum ExpenseCategory { RENT, UTILITIES, SALARIES, TRANSPORT, MAINTENANCE, MARKETING, SUPPLIES, LICENCES, OTHER }
record ExpenseCommand(ExpenseCategory category, String description, BigDecimal amount, LocalDate expenseDate, String paymentMethod, String reference) {}
record ExpenseView(UUID uid, String number, UUID branchUid, ExpenseCategory category, String description, BigDecimal amount,
                   LocalDate expenseDate, String paymentMethod, String reference, Instant createdAt, String createdBy) {}
record AccountView(String code, String name, AccountType type, BigDecimal balance) {}
record JournalLineView(String accountCode, String accountName, BigDecimal debit, BigDecimal credit) {}
record JournalEntryView(UUID uid, String number, LocalDate entryDate, String sourceType, String sourceReference, String description,
                        UUID branchUid, List<JournalLineView> lines, Instant createdAt) {}
record SalePosting(UUID saleUid, String number, UUID branchUid, LocalDate date, BigDecimal net, BigDecimal tax, BigDecimal cost,
                   BigDecimal changeDue, Map<String, BigDecimal> paymentsByMethod) {}
record ReturnPosting(UUID returnUid, String number, UUID branchUid, LocalDate date, BigDecimal net, BigDecimal tax, BigDecimal cost, String refundMethod) {}
record ReceiptPosting(UUID receiptUid, String number, UUID branchUid, LocalDate date, BigDecimal total) {}
interface ExpenseService {
  ExpenseView record(ExpenseCommand c);   // current branch; EXP-000001; posts its journal entry now; publishes expense.recorded
  Page<ExpenseView> list(ExpenseCategory category, LocalDate from, LocalDate to, PageQuery query);
}
interface Ledger {
  List<AccountView> accounts();           // seeds the default chart on first use (idempotent)
  Page<JournalEntryView> journal(LocalDate from, LocalDate to, PageQuery query);
  /** Idempotent per (sourceType, sourceUid): a redelivered event posts nothing new. */
  void postSale(SalePosting p);
  void postReturn(ReturnPosting p);
  void postReceipt(ReceiptPosting p);
}
// events
record ExpenseRecorded(EventMetadata metadata, UUID expenseUid, String number, UUID branchUid, String category, BigDecimal amount,
                       LocalDate expenseDate) implements DomainEvent {}   // "expense.recorded"
```
The default chart of accounts:

| Code | Account | Type |
|---|---|---|
| 1000 | Cash | ASSET |
| 1010 | Bank | ASSET |
| 1020 | Mobile Money | ASSET |
| 1100 | Accounts Receivable | ASSET |
| 1110 | Insurance Receivable | ASSET |
| 1200 | Inventory | ASSET |
| 2000 | Accounts Payable | LIABILITY |
| 2100 | Tax Payable | LIABILITY |
| 3000 | Owner's Equity | EQUITY |
| 3050 | Opening Balance Equity | EQUITY |
| 4000 | Sales Revenue | REVENUE |
| 4100 | Sales Returns | REVENUE |
| 5000 | Cost of Goods Sold | EXPENSE |
| 6000 | Rent | EXPENSE |
| 6010 | Utilities | EXPENSE |
| 6020 | Salaries | EXPENSE |
| 6030 | Transport | EXPENSE |
| 6040 | Maintenance | EXPENSE |
| 6050 | Marketing | EXPENSE |
| 6060 | Supplies | EXPENSE |
| 6070 | Licences | EXPENSE |
| 6090 | Other Expenses | EXPENSE |

Payment methods map to accounts: `CASH` → 1000, `CARD` → 1010, `MOBILE_MONEY` → 1020, `INSURANCE` → 1110, `CREDIT` → 1100.

Expenses and supplier payments are paid only from money accounts: `CASH` → 1000, `BANK_TRANSFER`, `CARD`, `CHEQUE` → 1010, `MOBILE_MONEY` → 1020; any other method is 422 `invalid_payment_method`. Their dates default to today in the pharmacy's time zone and may not be later (422 `future_date`). A supplier payment naming goods receipts settles each up to what is still open of it (`finance.supplier_payment_allocations`), else 422 `overpayment`.

Balances (`Ledger.accounts`), the trial balance, the balance sheet and VAT read `finance.account_daily_balances`
(PERF-4): one row per account, booking day and branch, kept by a trigger on `finance.journal_lines` in the same
transaction as each line (an atomic upsert), so they always equal the journal; `balanceMismatches` checks it. Journal
numbers are `JV-<booking year>-<000123>`, a gap-free series per pharmacy and year (`finance.journal_counters`, a
counter row taken by an upsert ... returning as the last step before the entry is inserted, PERF-14); numbers given
before (`JV-000123`) stay. The journal writer locks an entry's balance rows in account order before taking the number.

```java
// reconciliation (MON-13)
record UnpostedDocument(String sourceType, UUID sourceUid, String number, UUID branchUid, Instant recordedAt) {}
interface LedgerReconciliation {
  List<UnpostedDocument> unposted(int days);              // GET /finance/reconciliation; 422 invalid_days outside 1-92
  List<BalanceMismatch> balanceMismatches(int days);      // GET /finance/reconciliation/balances; 422 invalid_days outside 1-366
}
// the daily balances read model against the journal, per account, booking day and branch (PERF-4); empty when they agree
record BalanceMismatch(String accountCode, LocalDate day, UUID branchUid, BigDecimal journalDebit, BigDecimal journalCredit,
                       BigDecimal readModelDebit, BigDecimal readModelCredit) {}
// ports.outbound, implemented in composition (LedgerSourcesAdapter)
interface LedgerSources { List<UnpostedDocument> recorded(Instant from, Instant before); }
```

Input VAT (Batch 9a, STD-2; finance V9). The default chart gains **1150 VAT Receivable** (ASSET); a chart that lacks a
default account gets it on its next posting (`ChartOfAccounts.ensure` counts the default codes):
```java
// Postings.receipt: Dr 1200 (total - vat) and 1150 (vat) / Cr 2000 (total, noting the foreign amount).
// Postings.expense: Dr the expense account (amount - vat) and 1150 (vat) / Cr the money account (amount).
// ReceiptPosting += BigDecimal vat (base); the five- and seven-argument constructors stay (no VAT).
// ExpenseCommand += BigDecimal vatAmount (422 vat_exceeds_amount, vat_not_registered); ExpenseView += vatAmount;
//   ExpenseRecorded += vatAmount (reporting books the expense without it).
// VatSummary += BigDecimal inputVat (1150 debits - credits), netOutputVat (2100 credits - debits);
//   netPayable = netOutputVat - inputVat (negative: a credit to carry forward or claim).
// ports.outbound: VatRegistration { boolean vatRegistered(); } (composition: settings).
// Not yet: partial exemption (apportioning input VAT between taxable and exempt sales); verify with an accountant.
```

## reporting (`tz.co.pharmacy.modules.reporting`)

Read models via `JdbcTemplate` or `JdbcClient` upserts, all with RLS:
- `reporting.daily_sales`
- `reporting.daily_product_sales`
- `reporting.daily_payments`
- `reporting.daily_purchases`
- `reporting.daily_expenses`
- `reporting.processed_events` (`(tenant_uid, event_id)` primary key, for idempotency); markers older than
  `pharmacy.retention.processed-events-days` (30) are deleted nightly by the module's `RetentionTask`
  (`ProcessedEventsRetention`, through the definer function `reporting.purge_processed_events`)

The day is the local date in the tenant's timezone, from `ports.outbound.ReportingTenant`.

```java
record SaleFact(UUID eventId, Instant occurredAt, UUID branchUid, BigDecimal gross /* subtotal */, BigDecimal discount,
                BigDecimal tax, BigDecimal net /* total - tax */, BigDecimal cost, List<ProductFact> products, Map<String, BigDecimal> payments, int sign /* +1 sale, -1 return */) {}
record ProductFact(UUID productUid, String productName, int quantity, BigDecimal net, BigDecimal cost) {}
record PurchaseFact(UUID eventId, Instant occurredAt, UUID branchUid, BigDecimal total) {}
record ExpenseFact(UUID eventId, LocalDate date, UUID branchUid, String category, BigDecimal amount) {}
interface Projections { void sale(SaleFact f); void purchase(PurchaseFact f); void expense(ExpenseFact f); }
record Metric(BigDecimal value, BigDecimal previous, BigDecimal changePercent) {}
record TrendPoint(LocalDate date, BigDecimal total) {}
record TopProduct(UUID productUid, String productName, long quantity, BigDecimal net) {}
record PaymentMix(String method, BigDecimal amount, long count) {}
record StockFigures(long inStock, long lowStock, long outOfStock, long expiringSoon, long expired) {}
record DashboardView(String currency, int periodDays, Metric sales, Metric purchases, Metric grossProfit, Metric transactions,
                     long customers, StockFigures stock, List<TrendPoint> salesTrend, List<TopProduct> topProducts,
                     List<PaymentMix> paymentMix, List<Object> expiringBatches, List<Object> recentSales) {}
record SalesReportRow(LocalDate date, long invoices, BigDecimal gross, BigDecimal discount, BigDecimal tax, BigDecimal net, BigDecimal cost, BigDecimal profit) {}
record SalesReport(List<SalesReportRow> rows, SalesReportRow totals) {}
record ProductReportRow(UUID productUid, String productName, long quantity, BigDecimal net, BigDecimal cost, BigDecimal profit) {}
record ExpenseLine(String category, BigDecimal amount) {}
record ProfitLoss(BigDecimal revenue, BigDecimal costOfSales, BigDecimal grossProfit, List<ExpenseLine> expenses, BigDecimal totalExpenses, BigDecimal netProfit) {}
interface Reports {                          // branches = ExecutionContext.reportBranches()
  DashboardView dashboard(int days);
  SalesReport sales(LocalDate from, LocalDate to);
  List<ProductReportRow> products(LocalDate from, LocalDate to, int limit);
  ProfitLoss profitLoss(LocalDate from, LocalDate to);
  List<PaymentMix> payments(LocalDate from, LocalDate to);
}
// ports.outbound (adapters in composition)
interface ReportingTenant { ZoneId zone(); String currency(); int expiryAlertDays(); }   // current tenant → TenantService/SettingsService
interface DashboardFacts { StockFigures stock(Set<UUID> branchUids, int expiryAlertDays);
                           List<Object> expiringBatches(Set<UUID> branchUids, int withinDays, int limit);  // ExpiringBatchView items
                           List<Object> recentSales(Set<UUID> branchUids, int limit);                      // SaleSummaryView items
                           long customers(); }
```

## integrations (`tz.co.pharmacy.modules.integrations`)

```java
enum DeliveryStatus { PENDING, DELIVERED, FAILED }
record WebhookCommand(String name, String url, List<String> eventTypes, Boolean active) {}
record WebhookView(UUID uid, String name, String url, List<String> eventTypes, boolean active,
                   String secret /* only on create and rotate-secret, else null */,
                   Instant previousSecretUntil /* the old secret signs until then, after a rotation */,
                   Instant createdAt) {}
record DeliveryView(UUID uid, String eventType, UUID eventId, DeliveryStatus status, Integer responseStatus, int attempts, String lastError, Instant createdAt, Instant deliveredAt, Instant nextAttemptAt) {}
interface Webhooks {
  int MAX_WEBHOOKS = 10;       // per pharmacy: 422 webhook_limit
  List<String> eventTypes();   // sale.completed, sale.returned, goods.received, stock.adjusted, stock.low, product.changed, tenant.registered
  List<WebhookView> list();
  WebhookView create(WebhookCommand c);       // https url to a public host (422 webhook_url_not_allowed); secret whsec_<base64 32 bytes>, sealed at rest
  WebhookView change(UUID uid, WebhookCommand c);
  WebhookView rotateSecret(UUID uid);         // new secret returned once; the old one also signs for 24 h
  void delete(UUID uid);
  Page<DeliveryView> deliveries(UUID webhookUid, PageQuery query);
  /** Called by composition reactions: records a delivery per subscribed active webhook, then sends them side
      by side as CloudEvents signed per Standard Webhooks (webhook-id, webhook-timestamp,
      webhook-signature: v1,<base64 HMAC-SHA256 of "id.timestamp.body">; plus the old X-Pharmacy-Signature
      for one release), up to 3 attempts with backoff, recording the outcome. */
  void dispatch(UUID eventId, String eventType, Instant occurredAt, Object data);
  /** Due failed deliveries, claimed FOR UPDATE SKIP LOCKED with a lease, one lane per webhook. */
  int retryDue();
}
/** The SSRF rules of webhook targets for any host (SMTP servers reuse them). */
interface PublicAddresses { Optional<String> problem(String host); }
// Payments: SIMULATOR exists only under the sim, local (and test) profiles: elsewhere saving it in the
// registry, enabling it or pushing through it is 422 adapter_not_available, and it is not offered.
// verify(): a push request pays only a tender of its own method at its own branch: 422 payment_mismatch.
// Batch 8 (WEB-9): RequestPaymentCommand += String saleKey (integrations.payment_intents.sale_key, V6);
// IntentView += String saleKey; verify(methodCode, amount, reference, saleNumber, String saleKey): a request
// bound to another sale's key (or used by a sale without one) is 422 payment_mismatch; a request without a key
// pays any sale (older tills). The four-argument verify is a default passing null.

// ports.outbound (adapters in composition)
interface SecretSealing { String seal(String plain); String open(String sealed); }  // → platform Keyring, purpose webhooks (IntegrationsSealingAdapter)
```

## notifications (`tz.co.pharmacy.modules.notifications`): ports added for the outside-connection hardening

```java
// ports.inbound
// (Sealing was removed with OPS-5: provider and webhook secrets seal through the platform Keyring)
interface NotificationUsage { /* … */ long platformSmsThisMonth(UUID tenantUid, ZoneId zone); }  // SMS on the platform's account, the pharmacy's month
record DeliveryView(/* … */ Instant sentAt, String reason) {}   // reason: sms_cap_reached when the platform refused the message
record DeliveryDetail(/* … */ Instant sentAt, String reason) {}
TemplateKeys.SMS_CAP_REACHED = "tenant.sms_cap_reached"          // in-app notice to the admins, once a month
// ports.outbound (adapters in composition)
interface PublicHosts { Optional<String> problem(String host); }                 // → integrations PublicAddresses (SMTP host rule)
interface SmsAllowance { Allowance of(UUID tenantUid);                           // → tenancy Subscriptions + TenantService
                         record Allowance(Integer perMonth, String planName, ZoneId zone) {} }
```
SMTP providers (INT-2): host public (the webhook targets' rules), port 25/465/587/2525/2587 (422 `smtp_host_not_allowed`,
`smtp_port_not_allowed`), checked on save, on "Send test" and before every send; implicit TLS on 465, STARTTLS required
elsewhere; a changed host or port drops the stored secrets. SMS on the platform's account (INT-5) stop at the plan's
`sms_per_month`, counted from the delivery log in the pharmacy's calendar month: FAILED, reason `sms_cap_reached`.
## files (`tz.co.pharmacy.modules.files`)

```java
interface Files { /* the current tenant's files: beginUpload, completeUpload, uploadDirect, downloadUrl,
                     downloadLink, find, findUpload, attachments, delete. Never sees an archive (below). */ }
// beginUpload signs a PUT of the API's blob route whatever the store (size and type checked there, bytes
// streamed on); findUpload also sees a PENDING file (the complete step's permission check); delete marks
// DELETED and deletes the bytes after the commit, or queues them (FileDeletions).
/** The blob routes: PUT (uploads, every store; Content-Length over 10 MB is 413) and GET (local store only). */
interface SignedBlobs {
  void put(String key, long expires, String signature, String contentType, long size, InputStream content);
  Blob get(String key, long expires, String signature, String contentType, String disposition);
  record Blob(String contentType, String disposition, long size, InputStream content) {}
}
/** Archives the platform makes for the current tenant (the full data export), in the same store under
    tenants/{tenantUid}/exports/{fileUid}/{name}; files.files rows with owner_type DATA_EXPORT. */
interface Archives {
  String OWNER_TYPE = "DATA_EXPORT";
  FileView store(String name, String contentType, UUID ownerUid, Path content, long size);
  DownloadLink link(UUID fileUid, Duration ttl);   // presigned GET, Content-Disposition attachment; 404 file_not_found
  void delete(UUID fileUid);                       // marks DELETED; bytes deleted or queued (FileDeletions)
}
/** Platform scope: deletes from the store, queueing what fails in files.pending_deletes. */
interface FileDeletions {
  boolean delete(String storageKey, String reason);   // true: gone now; false: queued for a retry
  RetryOutcome retryDue(int limit);                    // FOR UPDATE SKIP LOCKED; backoff 1 h doubling, max 1 day
  record RetryOutcome(long deleted, long failed) {}
}
// ports.outbound (implemented in the module: storage.LocalObjectStorage, storage.S3ObjectStorage)
interface ObjectStorage {
  String name();                                                          // "local" or "s3"
  String presignGet(String key, String contentType, String disposition, Duration ttl);
  void put(String key, String contentType, InputStream content, long size);  // size -1: unknown; streams
  boolean exists(String key);
  long size(String key);                                                  // 404 file_not_found
  InputStream get(String key);                                            // 404 file_not_found
  void delete(String key);                                                // idempotent
}
```

Stores: `pharmacy.files.storage=local|s3`; S3 settings `pharmacy.files.s3.{bucket,region,endpoint,path-style,
prefix,server-side-encryption,kms-key-id}`, credentials from the AWS default chain (the ECS task role). The
one-off copy of a local directory to S3 is `--pharmacy.files.copy-local-to-s3=true`
(docs/runbook/files-on-s3.md).

Platform (not a module port, `tz.co.pharmacy.platform.persistence`): `exports.DataExportJobs` (the
`platform.data_exports` jobs: start, find, claim, heartbeat, ready, retry, fail, expiring, expired)
and `retention.RetentionTask` (a part of the nightly retention bound in composition).

Platform (not a module port, `tz.co.pharmacy.platform.crypto`, OPS-5):

```java
enum Purpose { TOTP, PROVIDERS, WEBHOOKS }        // each purpose's active key: pharmacy.sealing.<purpose>
class Keyring {                                    // named AES-256-GCM keys pharmacy.keys.<id>; legacy = pharmacy.access.encryption-key
  String seal(Purpose p, byte[] plain);            // v2:<keyId>:<base64>, purpose as associated data; unversioned while the purpose is on legacy
  String seal(Purpose p, String plain);
  byte[] open(Purpose p, String sealed);           // with the key the value names; IllegalStateException when none opens it
  String openText(Purpose p, String sealed);
  static String keyIdOf(String sealed);            // "legacy" for an unversioned value
}
record SealedColumn(String table, String column, Purpose purpose, boolean tenantScoped, String plainPrefix) {}
                                                   // a bean per sealed column, declared by its module (access, notifications, integrations)
class SealedValues { Map<String, Long> count(SealedColumn c); Batch reseal(SealedColumn c, long afterId, int limit); }
interface KeyRotation { Status status(); boolean start(); }   // bound in composition (KeyResealJob): GET /api/v1/platform/keys, POST .../reseal
```

## Batch 9-b: personal-data rights, dispensing records, TMDA (STD-5, STD-7, STD-8)

```java
// partners.ports.inbound (migration partners V8: customer_consents, data_subject_requests, customers.anonymised_at)
enum ConsentPurpose { SMS_RECEIPTS, MARKETING, INSURER_SHARING }   // allowedWithoutRecord(): SMS_RECEIPTS only
record ConsentView(UUID uid, ConsentPurpose purpose, Instant givenAt, String givenBy, Instant withdrawnAt,
                   String withdrawnBy, String note, boolean inForce) {}
record ConsentsView(List<Current> current, List<ConsentView> history) {
  record Current(ConsentPurpose purpose, String status /* GIVEN, WITHDRAWN, NONE */, Instant since, boolean effective) {}
}
interface CustomerConsents {
  ConsentsView consents(UUID customerUid);                                        // 404 customer_not_found
  ConsentsView record(UUID customerUid, ConsentPurpose p, boolean given, String note); // 409 customer_anonymised
  void apply(UUID customerUid, Map<ConsentPurpose, Boolean> choices);             // only the changes are recorded
  boolean allows(UUID customerUid, ConsentPurpose p);                             // every customer-message sender asks
}
enum RequestKind { ACCESS, CORRECTION, ERASURE, OBJECTION, RESTRICTION }
enum RequestStatus { OPEN, COMPLETED, REFUSED }
record DataSubjectRequestView(UUID uid, String number /* DSR-000001 */, RequestKind kind, RequestStatus status,
                              UUID customerUid, String customerCode, String customerName, Instant receivedAt,
                              LocalDate dueOn, Instant completedAt, String completedBy, String outcome, String note,
                              boolean overdue, Instant createdAt, String createdBy) {}
interface DataSubjectRequests {
  int DUE_DAYS = 30;                                                              // verify with counsel (C7)
  DataSubjectRequestView log(RequestKind k, UUID customerUid, LocalDate receivedOn, String note);
  Page<DataSubjectRequestView> list(RequestStatus s, RequestKind k, UUID customerUid, PageQuery q);
  Optional<DataSubjectRequestView> find(UUID uid);
  void requireOpen(UUID requestUid, RequestKind k, UUID customerUid);             // 404 request_not_found, 409 request_closed, 422 request_mismatch
  DataSubjectRequestView complete(UUID requestUid, RequestKind k, UUID customerUid, String outcome); // null uid: logged and completed now
  DataSubjectRequestView complete(UUID requestUid, String outcome);
  DataSubjectRequestView refuse(UUID requestUid, String reason);
}
interface PersonalData {                     // implemented in composition (PersonalDataService), SQL across the modules' tables
  record Export(String fileName, byte[] zip, DataSubjectRequestView request) {}
  Export export(UUID customerUid, UUID requestUid);                               // audited DATA_SUBJECT_EXPORT
  DataSubjectRequestView anonymise(UUID customerUid, UUID requestUid, String note); // 422 subject_has_balance, subject_under_legal_hold; 409 customer_anonymised
}
// CustomerView gains Instant anonymisedAt; CustomerService.change refuses an anonymised customer (409 customer_anonymised).

// sales.ports.inbound (migration sales V17 prescription_date, dispensed_by, dispensed_by_uid; V18 index by customer)
record PrescriptionDetails(String prescriberName, String prescriberRegistration, String reference, String patientName,
                           LocalDate prescriptionDate) { int VALID_MONTHS = 6; }   // the 4-argument constructor stays
// SaleView gains String dispensedBy, boolean prescriptionWithheld; withoutHealthDetails().
// SaleService.record refuses 422 prescription_incomplete, prescription_date_in_future, prescription_expired.
// Checkout refuses 403 dispense_not_allowed (member products) without sales.dispense_rx.

// catalogue.ports.inbound (migration catalogue V15 tmda_registration_number)
// ProductCommand and ProductView gain String tmdaRegistrationNumber (last; the old ProductCommand constructor stays).
// CatalogueService.controlledRegisterProducts(PageQuery) returns a Page, by name (was a List).

// insurance.ports.inbound: ClaimView.withoutDiagnosis().

// inventory.ports.inbound (migration inventory V14 adverse_reactions)
interface AdverseReactions {
  enum Sex { FEMALE, MALE }  enum Seriousness { SERIOUS, NOT_SERIOUS }
  enum SeriousReason { DEATH, LIFE_THREATENING, HOSPITALISATION, DISABILITY, CONGENITAL_ANOMALY, OTHER_MEDICALLY_IMPORTANT }
  enum Outcome { RECOVERED, RECOVERING, NOT_RECOVERED, RECOVERED_WITH_SEQUELAE, FATAL, UNKNOWN }
  record ReportCommand(...);  record AdverseReactionView(...);                    // see the source
  AdverseReactionView report(ReportCommand c);                                    // ADR-000001; 422 onset_in_future, serious_reason_required, invalid_therapy_dates
  Page<AdverseReactionView> list(String q, Set<UUID> branches, PageQuery q);
  Optional<AdverseReactionView> find(UUID uid);
}

// access: Permissions.SALES_DISPENSE_RX, HEALTH_VIEW, ADR_REPORT (migration access V19 backfills them).
// delivery: HealthFields (health.view) hides prescriptions, register patients and diagnosis codes.
```

## Batch 10 stream 5: the owner's decisions of 24 Nov 2026

```java
// tenancy.ports.inbound (migration tenancy V18): SettingsView and ChangeSettingsCommand gain, before version / last,
//   boolean sharedCounterPcs, boolean expiryProvisionEnabled, List<ProvisionBand> expiryProvisionBands,
//   VatApportionmentMethod vatApportionmentMethod, BigDecimal vatFixedRecoverablePercent, int vatYearEndMonth,
//   boolean vatRatioRoundUp (the 18-argument ChangeSettingsCommand constructor stays). SETTINGS_CHANGED is audited.
record ProvisionBand(int daysToExpiry, BigDecimal percent) {}
enum VatApportionmentMethod { AUTOMATIC, FIXED }

// access (migration access V24 users.password_long_enough_alone): SecurityOverview gains int minPasswordLength,
//   boolean passwordLongEnoughAlone. 422 password_too_short {minLength, twoFactor}; 409
//   password_too_short_without_two_factor {minLength} from TwoFactorService.disable and PasskeyService.remove.

// platform.approval (migration platform V12 root_approvals): RootApprovals request/list/find/claim/release/cancel.

// finance.ports.inbound (migrations finance V11 journal_lines_debit_or_credit, V12 expiry_provisions, vat_apportionments)
interface ExpiryProvisions { Optional<Run> find(YearMonth p); Run record(YearMonth p, LocalDate measuredOn, boolean enabled,
  List<Band> bands, List<BranchMeasure> branches); List<Run> list(LocalDate from, LocalDate to); }
interface VatApportionments { Optional<Run> find(YearMonth p, String kind); Run record(Measure m, LocalDate bookOn);
  BigDecimal expenseInputVat(LocalDate from, LocalDate to); List<Run> runs(LocalDate from, LocalDate to); }
interface MonthEndRuns { YearMonth lastCompleteMonth(); ExpiryProvisions.Run expiryProvision(YearMonth p);
  List<VatApportionments.Run> vatApportionment(YearMonth p); }               // implemented in composition (MonthEndBooks)
// Ledger gains postSaleDebitNote(...) and postSupplierDebitNote(...). VatSummary gains nonReclaimableInputVat,
//   inputVatBeforeApportionment. Accounts 1210, 5110, 5120, 5150 join the default chart.

// inventory.ports.inbound: StockQueries.stockByExpiry() -> List<ExpiryExposure(branchUid, expiryDate, cost)>.

// sales (migrations sales V23 debit_notes, V24 fiscal kind DEBIT_NOTE)
interface SaleDebitNotes { DebitNoteView issue(UUID saleUid, BigDecimal net, String taxCategory, String reason);
  List<DebitNoteView> ofSale(UUID saleUid); void fiscalise(UUID debitNoteUid); }
record SaleDebitNoteIssued(EventMetadata metadata, UUID debitNoteUid, String number, UUID saleUid, String saleNumber,
  UUID branchUid, UUID customerUid, String taxCategory, BigDecimal net, BigDecimal tax, BigDecimal total) {}
// FiscalDocumentKind gains DEBIT_NOTE; SalesSettings gains standardVatRatePercent(); VatCategoryLine gains
//   debitNotesNet, debitNotesTax (included in net and tax).

// purchasing (migration purchasing V11 supplier_debit_notes)
interface SupplierDebitNotes { DebitNoteView record(UUID receiptUid, BigDecimal net, BigDecimal vat, String reason,
  String reference); List<DebitNoteView> ofReceipt(UUID receiptUid); Totals totals(Instant from, Instant to);
  List<InputVat> inputVat(Instant from, Instant to); }
record SupplierDebitNoteRecorded(EventMetadata metadata, UUID debitNoteUid, String number, UUID goodsReceiptUid,
  UUID branchUid, UUID supplierUid, BigDecimal net, BigDecimal vat, BigDecimal total) {}
// SupplierActivity entries gain type DEBIT_NOTE; Totals.received counts receipts and debit notes.
```

## QA-IMP-1 (5 Dec 2026): an import's approval, machine-readable

No port changes; the import contract of delivery (`delivery.api.v1.imports`) and one problem member of `platform.approval`.

```java
// An import's approval_required (and approval_invalid) problem names the approval, in the members a single request's
//   403 approval_required carries, plus the branch it is bound to (the import's own X-Branch-Id, null for none):
record ImportApproval(String action, BigDecimal amount, String reference, UUID branchUid, boolean selfApproval) {}
record ImportProblem(Integer row, String column, String reason, String message,
  ImportApproval approval) {}                      // approval only on approval_required / approval_invalid, else absent
record ImportReport(String kind, int rows, int creating, int updating, boolean saved, int problemCount,
  List<ImportProblem> problems, List<ImportApproval> approvals) {}
// approvals: what the import needs, ONE PER ACTION, in the order the rows meet them (the services approve an import
//   once per action for the whole file: CatalogueService SCHEDULE_CHANGE, StockService LATE_OPENING_STOCK, a price
//   list's DEEP_PROMOTION at the file's deepest percent), so the first row of an action names its reference and amount.
//   The client asks POST /approvals for each (same action, amount, reference, branch) and sends the import again with
//   X-Approval: one token per approval, comma-separated. Approvals.require keeps the binding strict: another action,
//   reference, branch, person or a smaller amount is approval_invalid (nothing saved, the approval named again).
//   An action the check could not foresee comes back from the import as a new approval_required: asked and sent again
//   with the others (as a request needing two approvals does).
// Approvals.require: 403 approval_invalid now carries selfApproval too, as approval_required does.
```

## QA-IMP-2 (6 Dec 2026): one approval covers exactly what the import does

An import used to be approved once per action at the FIRST row's amount and reference, and that approval then covered
every other row of the action (morphine moved CONTROLLED to OTC on an approval naming paracetamol; 3,000,000 of opening
stock on an approval of 1.00). Now every import approval is asked once, at the end of the file, for the whole file.

```java
// CatalogueService: approveChangesTogether() / requireChangesApproval() (renamed, see QA round 2-3 above).
// StockService (for an import):
void openingStockTogether();          // collect late opening lines to the transaction's end
void requireOpeningStockApproval();   // one LATE_OPENING_STOCK approval for those collected
//   Lines collected and not approved are asked for before commit (fails closed).
// StockService.openingStock alone (QA-STOCK-5): LATE_OPENING_STOCK amount = the line's value, each unit valued as a
//   write-off is (StockControls.approvalUnitValue: its own cost when >0 and >= 10% of Normal, else the latest receipt
//   cost, the average held cost, the Normal price), so a cost-0 line is not 0; reference
//   "Opening stock <name> (<code>) <batch> × <quantity>". The ledger part of FRD-11 (no journal) is unchanged.

// platform.approval
final class ApprovalReference {           // MAX = 200 (POST /approvals reference limit), ITEMS_SHOWN = 50
  static String of(String head, List<String> items, List<String> content);  // head + first + " and N more" + " #" + digest
  static String of(String head, String first, int count, List<String> content);
  static String product(String name, String code);   // "Morphine 10mg (P00003)", name cut to 120
  static String digest(List<String> lines);          // base64url of the first 16 bytes of SHA-256 (22 chars)
  static String fit(String text, int max); static List<String> shown(List<String> items);
}
Optional<Approver> Approvals.require(String action, BigDecimal amount, String reference, List<String> items);
//   as require(action, amount, reference); its 403 (approval_required / approval_invalid) also carries
//   "items" (at most 50, words a person reads) and "itemCount".
static <T> T ApprovalContext.collecting(List<Refusal> needed, Supplier<T> dryRun);
//   for a run that is always rolled back (an import's check): every require that would answer 403
//   approval_required is added to needed and the run goes on as if approved, so the check lists every approval.
// Refusal.with(name, value): a value may now be a list of strings, numbers, booleans (the "items" member).
```

The rule per action (each reference fits 200 characters; the digest covers every item the approval covers, so an
approval for one file never approves another file that starts the same way, even one worth less):

| Action | Amount | Reference | items |
|---|---|---|---|
| SCHEDULE_CHANGE, changes to or from CONTROLLED | 0 (as one product's PUT) | `N controlled: <name> (<code>): <before> → <after>[ and N more] #<digest>` | `<name> (<code>): <before> → <after>` each |
| SCHEDULE_CHANGE, other class changes | 0 | `<name> (<code>): <before> → <after>[ and N more] #<digest>` (first by code) | same |
| LATE_OPENING_STOCK (opening-stock import) | sum of the lines' values (cost-0 rule above) | `Opening stock: <name> (<code>) <batch> × <qty>[ and N more] #<digest>` (first row) | `<name> (<code>) <batch> × <qty> = <value>` each |
| DEEP_PRICE (was DEEP_PROMOTION until 6 Dec 2026), product import raising Normal (and, since 6 Dec, cutting it past the maximum or to 0) | deepest percent (unchanged) | `<name> (<code>): Normal Sale <price>[ and N more] #<digest>` (deepest) | `<that>, <percent>%` each |
| DEEP_PRICE (was DEEP_PROMOTION), price-list import | deepest percent (unchanged) | `<plan>: <name> (<code>)[ (<min>+)]: <price>, <percent>%[ and N more] #<digest>` | the deep prices |

Controlled medicines: a file's changes to or from CONTROLLED never share an approval with other class changes; their
approval says "N controlled" and its items list each one. (Not one approval per controlled product: a request carries
at most 4 approvals, ApprovalContext.MAX_TOKENS, which would cap a file at 4 controlled changes.) Single saves (the
product form's PUT, a plan saved by hand, one opening line) keep their own references.

```java
// delivery.api.v1.imports (JSON): ImportApproval gains two members, absent when null:
record ImportApproval(String action, BigDecimal amount, String reference, UUID branchUid, boolean selfApproval,
  List<String> items,        // what the approval covers, words a manager reads (at most 50)
  Integer itemCount) {}      // how many it covers in all
// ImportReport.approvals: every approval the import needs, each once (action, amount, reference), no longer one per
//   action (a file may need two SCHEDULE_CHANGE approvals). The check collects them (ApprovalContext.collecting):
//   approvals asked for the whole file are problems on the file (row null), so a check names exactly the approvals
//   the import asks for. An approval that does not cover what the file does (the first row's, a smaller amount, an
//   approval for a changed file) is approval_invalid: nothing saved.
```

## Owner's pricing decisions of 6 Dec 2026 (api#141, #130, #131, #123, #137, #142)

No migration: who may approve is the `approvals.grant` permission, not a per-action grant, so every role that could
approve DEEP_PROMOTION approves DEEP_PRICE.

```java
// platform.approval.ApprovalActions
String DEEP_PRICE = "DEEP_PRICE";      // in ALWAYS (any amount needs a manager)
Set<String> TENANT_WIDE = Set.of(DEEP_PRICE, DEEP_PROMOTION);
static boolean needsAllBranches(String action);   // TENANT_WIDE and the request names no branch
// DEEP_PRICE: plan, price-list, branch and bulk prices more than PricingSettings.maxDiscountPercent() below Normal,
//   Normal raises above such prices (QA-PRICE-3), Normal cuts past the maximum (#137), and any price of 0.
//   DEEP_PROMOTION stays for promotions only (a 100% promotion keeps its rule).
// SelfApproval: default boolean allowed(String action);  // only all-branch approvers count for needsAllBranches
// Approvers (access): default Approver verify(login, password, code, client, boolean allBranches);
//   allBranches and the approver works at some branches only: 403 all_branches_required, field login (#131).
//   default boolean selfApprovalAllowed(boolean allBranches);
// POST /approvals: allBranches = ApprovalActions.needsAllBranches(action). Other actions keep their rule.

// platform.kernel
final class AllBranches {                     // #123, #131
  static final String REASON = "all_branches_required";
  static void require(String what, String field);   // 403 unless ExecutionContext.allBranches()
}
static boolean ExecutionContext.allBranches();     // every branch, root, or no person (no context)
static Refusal Refusal.busy(String reason, String detail, long retryAfterSeconds);   // 409 with Retry-After
final class Warnings {                         // per request, opened and cleared by the edge
  record Warning(String reason, String message, String field, UUID productUid, String product, String plan,
                 BigDecimal price, BigDecimal cost) {}
  static final String BELOW_COST = "below_cost"; static final int MAX = 50;
  static void add(Warning w); static List<Warning> drain();
}
// delivery.api.ApiResponse += List<Warnings.Warning> warnings   (absent when empty; drained when the answer is built)

// catalogue
// CatalogueService
BigDecimal highestNormalPrice(UUID productUid, Duration within);   // max(now, Normal price history in the window)
//   createProduct: a Normal price of 0 needs DEEP_PRICE 100, reference "<name> (<code>): Normal Sale 0.00".
//   changeProduct: a Normal cut of more than maxDiscountPercent in one save needs DEEP_PRICE (amount the cut in
//   percent of the old price, rounded up to the cent; reference "<name> (<code>): Normal Sale <new price>"), 0 needs
//   it at 100; a changed Normal needs a person who works at every branch (403 all_branches_required, sellingPrice).
// PricingSettings += default String branchName(UUID branchUid)
// PricingService.PricedLine += int discountLayers   // branch or plan price below Normal, plan rule, promotion
// PricingService: a price list (save, import, delete), a grid cell (Normal or plan), an applied bulk update and a
//   promotion for every branch (save, switch off; branchUid null now or before) need all branches (403
//   all_branches_required; field null, plan, plan, branchUid).
// Plans out of their dates (validFrom after today, validTo before today) are left out of the deep-price checks:
//   a plan save, a grid cell, a bulk update and the Normal-raise dependents (PriceListItemRepository.lowestActiveOf
//   reads plans in their dates). A save that brings a plan into its dates counts as switching it on.
// QA-PRICE-8 references (DEEP_PRICE):
//   grid plan cell:   "<plan≤60>: <name> (<code>)[ (<min>+)]: <price>, <percent>%"
//   branch price:     "Branch price at <branch>: <name> (<code>): <price>, <percent>%"
//   price list (by hand or import), plan bulk:
//                     "<plan≤60>: <deepest>[ and N more] #<digest>", items = every such price, "Rule: <p>% below
//                     Normal" last when the rule is deep; a deep rule alone: "<plan>: rule, <p>% below Normal"
//   Normal (single):  "<name> (<code>): Normal Sale <price>"
//   Normal bulk:      "<deepest>: Normal Sale <price>[ and N more] #<digest>", items "<that>, <percent>%"
// A price of 0 counts as 100% below Normal, whatever Normal is, and always needs a manager.
// below_cost warning: a Normal, plan, price-list, branch or bulk price set below the product's cost price
//   (catalogue costPrice), when it changes: saved, and the answer's "warnings" names it.
// QA-PRICE-7: DeepPrices.hold that waits past the lock timeout: 409 prices_busy, Retry-After 1, "Another price
//   change for these medicines is still saving. Try again in a moment." An import reports the same reason (row
//   null); other lost locks in an import are busy_try_again, not not_saved.

// sales: SaleLineCommand += BigDecimal normalPrice, int discountLayers (checkout fills them from PricedLine)
// SaleService.record (#130): discounts stack. A product line whose discountLayers + (sale discount > 0 ? 1 : 0)
//   >= 2 and whose price after the sale's discount is more than maxDiscountPercent below normalPrice needs
//   DEEP_DISCOUNT: one approval per sale, amount max(deepest line percent, sale discount), reference
//   "Sale <key>: <name>: <net> (Normal <normal>), <percent>%" (one line) or ApprovalReference.of("Sale <key>: ",
//   lines, digest) with items. Only the sale discount past the maximum: unchanged (amount the percent, "Sale <key>").
//   Promotions still do not apply on top of a plan's price (unchanged).

// inventory: ProductCatalogue += default BigDecimal highestNormalPrice(UUID productUid, Duration within)
// StockControls.approvalUnitValue: the Normal price it falls back to (and the 10% cost floor) is the higher of the
//   Normal price now and the highest of the last 30 days (#137).
## Round 5 money (6 Dec 2026): the owner's money decisions and the money defects

The owner's decisions of 6 Dec 2026 (debit notes, VAT rate, overpayment, payment method, lost vouchers) and QA-FIN-5,
QA-FIN-6, QA-FX-1, QA-SALES-3, QA-SALES-4 (api#103, #104, #105, #107, #108, #116, #120).

```java
// platform.approval.ApprovalActions: four actions. Approvals are granted by approvals.grant (no per-action grants,
//   no migration): the Administrator and Branch Manager presets, as for the other money actions.
CUSTOMER_DEPOSIT   // ABOVE_LIMIT: the part of a customer payment above what is owed (amount = that excess)
DEBIT_NOTE         // ABOVE_LIMIT: a sales debit note (amount = its total with VAT)
FX_RATE_JUMP       // ALWAYS: a manual rate more than pharmacy.fx.max-rate-change-percent from the last (amount = change %)
VOUCHER_REISSUE    // ABOVE_LIMIT: a lost voucher reissued (amount = its balance)

// platform.kernel
static final BigDecimal Checks.MAX_VAT_RATE_PERCENT = 25;
static BigDecimal Checks.vatRate(BigDecimal value, String field);   // null = 0; outside 0..25: 422 invalid_vat_rate
                                                                    //   (field, members min 0, max 25)
static Refusal Refusal.tooManyRequests(String reason, String detail, String field, long retryAfterSeconds);
// platform.persistence.IdempotencyKeys
Outcome reserve(String key, String method, String path, String bodyFingerprint, UUID userUid, UUID branchUid);
//   the branch is kept with the fingerprint ("<sha256>@<branch uid>", no new column): the same user replaying a key
//   at another branch gets Mismatch (422 idempotency_key_reused). A row stored before (fingerprint alone) still
//   replays for its user until it expires (24 h). The edge passes the request's branch.

// tenancy: SettingsService.change defaultTaxRatePercent -> Checks.vatRate. catalogue: ProductCommand.taxRatePercent
//   -> Checks.vatRate (it only picks STANDARD or zero-rated; the product is sold at the standard rate).

// sales
interface SaleDebitNotes {
  DebitNoteView issue(UUID saleUid, BigDecimal net, String taxCategory, String reason);
    // + 422 debit_note_on_returned_sale (sale RETURNED, field saleUid, member saleNumber),
    //   invalid_amount_precision (netAmount, member decimals); above the approval limit 403 approval_required
    //   DEBIT_NOTE, amount = total, reference "Debit note on <sale number>, <total plain>".
  DebitNoteQuote quote(UUID saleUid, BigDecimal net, String taxCategory);   // same checks, no approval, no write
  record DebitNoteQuote(UUID customerUid, String saleNumber, BigDecimal net, BigDecimal tax, BigDecimal total) {}
}
//   Delivery (POST /sales/{uid}/debit-notes): quote -> CustomerCredit.checkCredit(customer, total) (422
//   credit_limit_exceeded with field netAmount, or account_on_hold) -> issue -> charge, one transaction.
interface Vouchers {
  VoucherView reissue(UUID uid, String reason);
    // old voucher VOID + replacedByVoucherUid; new voucher: old balance, expiry, holder, branch, generated code,
    //   paidBy "REISSUE" (no shift counts its cash), replacesVoucherUid. The answer carries the new code in full
    //   (once). 422 reason_required, voucher_not_active, voucher_expired; 404 voucher_not_found (other branch);
    //   403 approval_required VOUCHER_REISSUE (amount balance, reference "Voucher ••••XXXX"). Audited
    //   VOUCHER_REISSUED (masked codes, reason). Publishes voucher.reissued.
  record VoucherView(..., String createdBy, UUID replacesVoucherUid, UUID replacedByVoucherUid) {}   // two components
}
record VoucherReissued(EventMetadata metadata, UUID voucherUid, String code, UUID replacesVoucherUid,
  String replacedCode, UUID branchUid, BigDecimal balance, String reason) implements DomainEvent {}  // "voucher.reissued"
// Vouchers.issue with a chosen code: 422 weak_voucher_code (field code, members rule too_short | one_character |
//   sequential, minLength 8): at least 8 letters/digits (dashes and spaces not counted), not one character
//   repeated, not a run up or down.
// At the till (VouchersImpl.spend): an unknown code counts against the cashier at the branch (SharedWindows kind
//   "voucher-code", key tenant:user:branch); pharmacy.vouchers.wrong-code-limit (5) within wrong-code-window
//   (PT15M) locks for wrong-code-lock (PT15M): 429 voucher_attempts_exceeded (field the payment's reference,
//   retryAfterSeconds, Retry-After, members limit, windowMinutes), even for a right code.
// SaleService.claimIdempotencyKey: a sale made by another user or at another branch is 422 idempotency_key_reused
//   without its uid or number (a sale with no created_by_uid matches on its branch). No migration.
// TillEvents.record: value with more decimals than the currency: 422 invalid_amount_precision.
// sales V25: sales.vouchers + replaces_voucher_uid uuid, replaced_by_voucher_uid uuid (nullable, no default).

// receivables
record ReceivePaymentCommand(UUID customerUid, BigDecimal amount, String method, String reference, LocalDate date,
  List<UUID> allocateTo, String currency, BigDecimal exchangeRate, boolean deposit) {}
  // the eight-argument constructor stays (deposit false).
// receivePayment: method required (422 payment_method_required, field method, member methods); under the
//   customer's credit lock, an amount (in the base currency) above max(balance, 0) is 422 payment_exceeds_balance
//   (field amount, members balance, amount, excess, currency) unless deposit; a deposit's excess above the approval
//   limit is 403 approval_required CUSTOMER_DEPOSIT (amount the excess, reference "Deposit for <customer name>").
//   Booked as before: Dr the money account / Cr 1100 for the whole payment (the excess is account credit).
//   Checkout's excess left on account at the till is a deposit (same approval).

// purchasing: SupplierDebitNotes.record: netAmount/vatAmount with too many decimals 422 invalid_amount_precision;
//   VAT above round(net x 25%) 422 invalid_vat_amount (field vatAmount, members max, maxRatePercent); a supplier
//   reference already on a debit note of the same supplier (any case) 422 duplicate_debit_note (field
//   supplierReference, members number, supplierReference), checked under an advisory lock. The reference stays
//   optional.
// purchasing V12: partial unique index supplier_debit_notes_unique_reference (tenant_uid, supplier_uid,
//   lower(supplier_reference)) where supplier_reference is not null, built only when no duplicates exist
//   (otherwise a WARNING lists them and the application check alone holds).

// fx: ExchangeRates.record: a rate more than pharmacy.fx.max-rate-change-percent (20) from the pair's rate in force
//   (direct or inverse) is 403 approval_required FX_RATE_JUMP (amount = change %, reference "<BASE>/<QUOTE> <rate>",
//   members previousRate, rate, changePercent, maxChangePercent) and not saved; approved, it is saved and audited
//   EXCHANGE_RATE_JUMP. refresh() skips (logs) a provider rate past the same change.

// finance
void Ledger.postVoucherReissued(UUID voucherUid, String code, String replacedCode, UUID branchUid, LocalDate date,
  BigDecimal balance);   // source VOUCHER, the new voucher's uid: Dr 2300 / Cr 2300 (2300 unchanged)
## R5 stock (6 Dec 2026): the owner's stock decisions and edge hardening

No migrations. New members are added at the end of their records.

```java
// inventory: StockService.receive / openingStock (every receive path: a goods receipt, opening stock, an import)
//   Stock received into a batch already held takes the weighted average only when it is exact in minor units
//   (Batch.averagedWith(held, quantity, value, scale) -> Optional, CostShare.average). Otherwise:
//     - a batch number given by the user: 422 receipt_cost_not_exact, field batchNumber,
//       members batch, product, batchUnitCost ("... Receive them under another batch number.");
//     - the implicit batch "-" (a product without batches of its own): the units go to a batch of their own named
//       after the receipt's reference (the GRN number), itself refused when held at a cost that does not average.
//   A new or empty batch whose value does not share evenly over the units (a foreign-currency receipt) keeps the
//   exact share; the remainder unit(s) go to batch "<batch>-R" (as break bulk does), never rounded.
//   No rounding gain or loss is ever posted from a receipt (BatchCostAveraged.rounding is always 0).
//   Cost-0 lines are allowed (bonus stock); they are flagged, not refused (decision 2).
// StockSummaryView += long noCostBatches, long noCostQuantity   // batches held at cost 0 and their units
// adjust: an increase of a controlled medicine needs CONTROLLED_ADJUSTMENT (always); a decrease keeps
//   CONTROLLED_WRITE_OFF. StockControls.approveChange(controlled, increase, value, reference).
// StockCounts.post: a controlled gain needs CONTROLLED_ADJUSTMENT, a controlled loss CONTROLLED_WRITE_OFF; a count
//   with both needs both (one X-Approval header, two tokens).
// events
record OpeningStockRecorded(EventMetadata metadata, UUID productUid, String productName, UUID batchUid,
  String batchNumber, int quantity, BigDecimal unitCost, BigDecimal value, UUID movementUid)
  implements DomainEvent {}   // "stock.opening_recorded", after an OPENING movement worth more than 0

// purchasing
// ReceiptLineView += boolean noCost                       // unit cost 0
// GoodsReceiptView += int noCostLines, int noCostQuantity
// reports: GET /reports/stock-valuation, per branch += noCostBatches, noCostQuantity
// (the no-cost members are cost fields: hidden without inventory.cost, CostFields.NAMES)

// catalogue: PackagingService
//   unitsPerPack above pharmacy.catalogue.max-units-per-pack (10000, PHARMACY_MAX_UNITS_PER_PACK):
//   422 units_per_pack_too_large, field unitsPerPack, members maxUnitsPerPack, unitsPerPack.
//   Every change of a pack link is audited: PACK_LINK_CHANGED (entity PackLink, before null on create; before and
//   after hold packProductUid, packProduct "<name> (<sku>)", unitProductUid, unitProduct, unitsPerPack; nothing
//   when unchanged) and PACK_LINK_REMOVED. Links already above the cap stay as they are.

// platform.approval: ApprovalActions.CONTROLLED_ADJUSTMENT (in ALWAYS). Granted by approvals.grant as the others.

// finance (FRD-11, #138): opening stock is booked
// Postings.openingStock(value): Dr 1200 Inventory / Cr 3050 Opening Balance Equity, at the batch cost.
void Ledger.postOpeningStock(UUID movementUid, String reference, UUID branchUid, LocalDate date, BigDecimal value);
//   source type OPENING_STOCK, source uid the movement, number "OPN-<uid>"; LedgerReactions on OpeningStockRecorded.
// Postings.opening(..., BigDecimal inventoryBooked): the opening balances' inventory first clears what 3050 holds
//   (Dr 3050 up to its balance), and only the rest is Dr 1200, so stock booked line by line is not counted twice.
// LedgerSources (reconciliation): OPENING_STOCK movements are expected to be posted from the pharmacy's first
//   posted one onwards; older ones (before this release) are not reported as unposted. No backfill.
// Ledger health: the daily balances still equal the journal; the opening stock recorded before this release
//   stays outside the ledger (a known gap; read-only query in OwnerStockDecisionsTest.OWNER_GAP_QUERY).

// delivery.edge (QA-AUTH-10 #124, QA-OPS-5 #85)
@Component class TrustedProxies {   // pharmacy.edge.trusted-proxies (default "private"), pharmacy.edge.client-ip-header
  boolean trusts(String address); boolean secure(HttpServletRequest request); }
// ClientAddress.of(request, trusted): headers only from a trusted peer; X-Real-IP only in X-Real-IP mode;
//   X-Forwarded-For from the right, skipping trusted hops.
// SecurityHeaders: Strict-Transport-Security: max-age=31536000; includeSubDomains on HTTPS responses only
//   (TLS, or X-Forwarded-Proto: https from a trusted proxy).
// access: PUT /api/v1/payment-methods needs a recent sign-in (stepUp, 403 reauthentication_required, QA-AUTH-8 #102).
// access: Passwords refuses long common passwords too (common_password): a repeated piece, a common word or keyboard
//   walk with digits or symbols around it, after leet mapping (passwordpassword, Password1234567, qwertyuiop12345).
```
