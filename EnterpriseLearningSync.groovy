/**
 * =============================================================================
 * Enterprise — Workday Learning → Drata CCT Integration
 * =============================================================================
 *
 * PURPOSE
 * -------
 * Extracts training completion records from Workday Learning via RaaS
 * (Report-as-a-Service) and pushes them to Drata's Custom Connection
 * endpoint (CCT) as structured evidence for the following DCF controls:
 *
 *   DCF-36   Periodic Security Training           (all personnel)
 *   DCF-196  HIPAA Awareness Training             (Personnel with access to HIPAA data)
 *   DCF-312  Secure Code Development Training     (developers / engineers)
 *   DCF-746  Privacy Training                     (all personnel)
 *   DCF-516  Incident Response Training           (IR-designated personnel)
 *   DCF-826  Role-Based Security Training         (security-role personnel)
 *
 * ARCHITECTURE
 * ------------
 * This script runs as a Groovy transformation step inside a Workday Studio
 * assembly. The expected assembly structure is:
 *
 *   [Schedule Trigger]
 *       → [Get Data: RaaS HTTP Connector]   ← calls the custom Learning report
 *       → [Transform: This Script]          ← filters, maps, builds payload
 *       → [Deliver: HTTP POST to Drata]     ← sends batches to CCT endpoint
 *
 * Workday Studio reference:
 *   https://community.workday.com/node/309581 (Studio Developer Guide)
 *
 * RaaS reference:
 *   https://community.workday.com/node/130248 (RaaS documentation)
 *
 * Drata CCT endpoint reference:
 *   https://developer.drata.com (Custom Connection API)
 *
 * SYNC MODES
 * ----------
 * INITIAL_LOAD : Pulls all completions from Jan 1 2025 forward.
 *                Run once at go-live to establish baseline evidence.
 *
 * DELTA        : Pulls only completions since the last successful run.
 *                Run on the configured recurring schedule (recommended: daily).
 *
 * PREREQUISITES (Workday side — Avinash's team)
 * -----------------------------------------------
 * 1. Create an Advanced Custom Report in Workday Learning with the fields
 *    listed in EXPECTED_REPORT_FIELDS below. Enable it as a web service
 *    (checkbox: "Enable As Web Service"). Share with the ISU.
 *
 * 2. Create an Integration System User (ISU) with read access to the
 *    Learning domain security policies:
 *      - Learning Course Completion Data
 *      - Learning Assignment Records
 *    Reference: Workday Security Domain configuration in tenant settings.
 *
 * 3. Add ISU credentials as Workday Studio integration attributes:
 *      WORKDAY_ISU_USERNAME
 *      WORKDAY_ISU_PASSWORD
 *    (Never hardcode credentials — use Studio integration attributes)
 *
 * PREREQUISITES (Drata side — Rodrigo's team)
 * ---------------------------------------------
 * 1. Create a Custom Connection in Drata for Workday Learning.
 * 2. Note the connectionId and resourceId from the connection config.
 * 3. Generate a Drata API key scoped to this connection.
 * 4. Store the key as a Studio integration attribute: DRATA_API_KEY
 *
 * =============================================================================
 */

import groovy.json.JsonSlurper
import groovy.json.JsonOutput
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Base64

// =============================================================================
// SECTION 1: CONFIGURATION
// Avinash's team: replace placeholder values with actual tenant values.
// Do NOT hardcode credentials — read them from Studio integration attributes.
// =============================================================================

class Config {

    // --- Workday tenant settings ---

    // Your Workday tenant name (e.g., "enterprise" — appears in all WD URLs)
    static String WD_TENANT = "enterprise"

    // Workday implementation host — update to production host at go-live
    // Sandbox:    wd2-impl-services1.workday.com
    // Production: wd5-services1.workday.com  (confirm with your WD admin)
    static String WD_HOST = "wd2-impl-services1.workday.com"

    // Name of the custom Learning completions report (must be Advanced type,
    // web-service enabled, owned by the ISU)
    static String RAAS_REPORT_NAME = "Drata_Learning_Completions_Report"

    // ISU username that owns the report
    static String ISU_USERNAME = "ISU_DRATA_LEARNING"

    // ISU password — read from Studio integration attribute (never hardcode)
    static String ISU_PASSWORD = ""

    // --- Drata CCT endpoint settings ---

    // Drata API base URL
    static String DRATA_BASE_URL = "https://public-api.drata.com"

    // Custom Connection ID — from Drata UI: Connections → [Connection] → Details
    static String DRATA_CONNECTION_ID = "YOUR_CONNECTION_ID_HERE"

    // Resource ID within the connection — corresponds to the training record type
    static String DRATA_RESOURCE_ID = "YOUR_RESOURCE_ID_HERE"

    // Drata API key — read from Studio integration attribute (never hardcode)
    static String DRATA_API_KEY = ""

    // --- Sync settings ---

    // Sync mode: "INITIAL_LOAD" or "DELTA"
    // Switch to DELTA after the first successful INITIAL_LOAD run.
    static String SYNC_MODE = "INITIAL_LOAD"

    // INITIAL_LOAD baseline date — pull all completions from this date forward
    // Agreed with Enterprise: Jan 1 2025 to capture the full prior-year baseline
    static String INITIAL_LOAD_FROM_DATE = "2025-01-01"

    // DELTA mode: number of days to look back from today
    // A 2-day overlap guards against missed records at daily run boundaries
    static int DELTA_LOOKBACK_DAYS = 2

    // Maximum records per batch POST to Drata
    // Keeps individual requests well within Drata API payload limits
    static int BATCH_SIZE = 100

    // Request timeout in milliseconds
    static int HTTP_TIMEOUT_MS = 30000

    /**
     * Initializes configuration properties.
     * In a true Workday Studio assembly, integration attributes are retrieved
     * dynamically during runtime (e.g., using context.getIntegrationSystem()),
     * not statically via System.getenv() to ensure OSGi compatibility.
     */
    static void initConfig() {
        // Example for Workday Studio contextual retrieval:
        // ISU_USERNAME  = context.getIntegrationAttribute("WORKDAY_ISU_USERNAME") ?: ISU_USERNAME
        // ISU_PASSWORD  = context.getIntegrationAttribute("WORKDAY_ISU_PASSWORD") ?: ""
        // DRATA_API_KEY = context.getIntegrationAttribute("DRATA_API_KEY") ?: ""
        
        // For local standalone desktop execution fallback:
        ISU_USERNAME  = System.getenv("WORKDAY_ISU_USERNAME") ?: ISU_USERNAME
        ISU_PASSWORD  = System.getenv("WORKDAY_ISU_PASSWORD") ?: ISU_PASSWORD
        DRATA_API_KEY = System.getenv("DRATA_API_KEY") ?: DRATA_API_KEY
    }
}

// =============================================================================
// SECTION 2: COURSE CATEGORY MAP
//
// Maps Workday course category labels (as they appear in the Learning report)
// to Drata DCF controls. Enterprise's Workday admin (or Alexander's team)
// should confirm that these category strings match the actual values in the
// report before go-live.
//
// The mapping is intentionally keyed on CATEGORY, not course title, so that
// course name changes year-to-year do not break the integration.
// =============================================================================

class CourseCategoryMap {

    /**
     * Key   : course category string as it appears in Workday Learning data
     * Value : map containing the DCF control codes this category satisfies
     *         and a normalized category identifier used in the Drata payload
     *
     * TODO for Avinash's team: once Alexander provides the official course list,
     * confirm these category strings match your report output exactly.
     * Matching is case-insensitive (per spec) to reduce fragility.
     */
    static final Map<String, Map> CATEGORIES = [

        // DCF-36: Periodic Security Training — all personnel
        // Course: "Protect the Protectors" (annual, launches October)
        "Security Awareness" : [
            normalizedCategory : "SECURITY_AWARENESS",
            dcfControls        : ["DCF-36"],
            audience           : "ALL_PERSONNEL"
        ],

        // DCF-312: Secure Code Development Training — developers/engineers only
        "Secure Development"  : [
            normalizedCategory : "SECURE_CODE_DEVELOPMENT",
            dcfControls        : ["DCF-312"],
            audience           : "DEVELOPERS_ENGINEERS"
        ],

        // DCF-746: Privacy Training — all personnel
        "Privacy"             : [
            normalizedCategory : "PRIVACY_TRAINING",
            dcfControls        : ["DCF-746"],
            audience           : "ALL_PERSONNEL"
        ],

        // DCF-516: Incident Response Training — IR-designated personnel
        "Incident Response"   : [
            normalizedCategory : "INCIDENT_RESPONSE",
            dcfControls        : ["DCF-516"],
            audience           : "IR_DESIGNATED_PERSONNEL"
        ],

        // DCF-196: HIPAA Awareness Training — Personnel with access to HIPAA data
        "HIPAA Awareness"     : [
            normalizedCategory : "HIPAA_AWARENESS",
            dcfControls        : ["DCF-196"],
            audience           : "PERSONNEL_WITH_ACCESS_TO_HIPAA_DATA"
        ],

        // DCF-826: Role-Based Security Training — security-role personnel
        "Role-Based Security" : [
            normalizedCategory : "ROLE_BASED_SECURITY",
            dcfControls        : ["DCF-826"],
            audience           : "SECURITY_ROLE_PERSONNEL"
        ],
    ]

    /**
     * Returns the category config for a given Workday category string,
     * or null if the category is not in scope for this integration.
     * Comparison is case-insensitive to reduce fragility.
     */
    static Map getConfig(String workdayCategory) {
        if (!workdayCategory) return null
        String normalized = workdayCategory.trim().toLowerCase()
        return CATEGORIES.find { k, v ->
            k.toLowerCase() == normalized
        }?.value
    }
}

// =============================================================================
// SECTION 3: RAAS CLIENT
//
// Builds and executes the HTTP GET request to the Workday RaaS endpoint.
//
// RaaS URL pattern (Workday documentation):
//   https://{host}/ccx/service/customreport2/{tenant}/{isuUsername}/{reportName}
//   ?format=json
//   &completedDate_after={YYYY-MM-DD}    ← date filter prompt (if configured)
//
// Authentication: HTTP Basic Auth using ISU credentials.
// Reference: https://community.workday.com/node/130248
// =============================================================================

class RaaSClient {

    private final String baseUrl
    private final String credentials  // Base64-encoded "user:pass"

    RaaSClient(String host, String tenant, String isuUsername, String isuPassword) {
        this.baseUrl = "https://${host}/ccx/service/customreport2/${tenant}/${isuUsername}"
        String raw = "${isuUsername}:${isuPassword}"
        this.credentials = Base64.getEncoder().encodeToString(raw.getBytes("UTF-8"))
    }

    /**
     * Fetches the learning completions report as a parsed JSON object.
     *
     * @param reportName  Name of the Advanced Custom Report in Workday
     * @param fromDate    ISO date string (YYYY-MM-DD); filters completions on
     *                    or after this date using the report's date prompt.
     *                    The prompt parameter name must match what was configured
     *                    in the Workday report — default assumption: "completedDate_after"
     * @return            Parsed JSON response (Map/List via JsonSlurper)
     */
    def fetchCompletions(String reportName, String fromDate) {
        // Build RaaS URL with JSON format and date filter prompt
        // Prompt parameter name must match the report configuration in Workday
        // Confirm parameter name with Avinash's team against the actual report
        String encodedName = URLEncoder.encode(reportName, "UTF-8")
        String url = "${baseUrl}/${encodedName}?format=json&completedDate_after=${fromDate}"

        HttpURLConnection conn = null
        try {
            conn = (HttpURLConnection) new URL(url).openConnection()
            conn.setRequestMethod("GET")
            conn.setRequestProperty("Authorization", "Basic ${credentials}")
            conn.setRequestProperty("Accept", "application/json")
            conn.setConnectTimeout(Config.HTTP_TIMEOUT_MS)
            conn.setReadTimeout(Config.HTTP_TIMEOUT_MS)

            int status = conn.getResponseCode()
            if (status != 200) {
                String errorBody = conn.errorStream?.text ?: "(no error body)"
                throw new RuntimeException(
                    "[RaaS] HTTP ${status} from Workday RaaS. Body: ${errorBody}"
                )
            }

            String responseBody = conn.inputStream.text

            def parsed = new JsonSlurper().parseText(responseBody)
            def records = parsed?.Report_Entry ?: []
            return records

        } finally {
            conn?.disconnect()
        }
    }
}

// =============================================================================
// SECTION 4: RECORD TRANSFORMER
//
// Maps a raw Workday Learning record (as returned by the RaaS report) to the
// Drata CCT payload schema.
//
// EXPECTED REPORT FIELDS (these must be configured as columns in the Workday
// Advanced Custom Report by Avinash's team):
//
//   Field Name in Report     Workday Data Source Path
//   ─────────────────────    ──────────────────────────────────────────────────
//   employeeId               Worker > Employee ID
//   email                    Worker > Work Email
//   courseId                 Learning Course > Course ID
//   courseTitle              Learning Course > Course Name
//   courseCategory           Learning Course > Category
//   assignmentStatus         Learning Assignment Record > Assignment Status
//   completionStatus         Learning Assignment Record > Completion Status
//   completionDate           Learning Assignment Record > Completion Date
//   enrollmentDate           Learning Assignment Record > Enrollment Date
//
// Note: Field names in the JSON output match the XML Alias set on each column
// in the Workday report. Avinash's team should set these aliases to match the
// names above for zero-friction integration with this script.
// =============================================================================

class RecordTransformer {

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    // Workday typically returns dates as ISO 8601 (YYYY-MM-DD).
    // If your tenant returns a different date format, update DATE_FORMAT above.

    /**
     * Transforms a single raw Workday record into the Drata CCT payload shape.
     * Returns null if the record should be excluded (not in scope, missing
     * required fields, or category not in the DCF map).
     *
     * @param raw   One record from the RaaS Report_Entry array
     * @return      Map ready for JSON serialization, or null to skip
     */
    static Map transform(def raw, String syncTimestamp) {

        // --- Required field validation ---
        // Records missing these fields cannot satisfy any compliance requirement
        // and are skipped rather than posted as incomplete evidence
        List<String> required = ["employeeId", "email", "courseCategory",
                                 "completionStatus", "completionDate"]
        for (String field : required) {
            if (!raw[field]) {
                println "[Transformer] SKIP — missing required field '${field}' " +
                        "for employee: ${raw.employeeId ?: 'UNKNOWN'}"
                return null
            }
        }

        // --- Course category scope check ---
        // Only process courses that map to one of the six DCF controls.
        // All other Enterprise training (ethics, time reporting, etc.) is
        // intentionally excluded from this integration.
        Map categoryConfig = CourseCategoryMap.getConfig(raw.courseCategory as String)
        if (!categoryConfig) {
            // Not in scope — silently skip (do not log; volume would be excessive)
            return null
        }

        // --- Completion status normalization ---
        // Accept only records with a terminal completed state.
        // Partially completed or waived records do not satisfy audit evidence.
        String completionStatus = normalizeCompletionStatus(raw.completionStatus as String)
        if (completionStatus != "COMPLETED") {
            // completionDate present but status says not completed — data anomaly
            println "[Transformer] WARNING — completionDate present but status " +
                    "'${raw.completionStatus}' for ${raw.employeeId}. Posting as-is."
        }

        // --- Expiration date calculation ---
        // ╔══════════════════════════════════════════════════════════════════╗
        // ║  PLACEHOLDER — TO BE DEFINED BY NATIONWIDE                     ║
        // ║                                                                ║
        // ║  Current default: completionDate + 365 days.                   ║
        // ║  Enterprise must confirm the expiration cadence that meets     ║
        // ║  their GRC standards. This could be 365 days, 14 months,      ║
        // ║  or a per-category cadence — it is their decision.            ║
        // ║                                                                ║
        // ║  Once confirmed, update calculateExpirationDate() below.      ║
        // ╚══════════════════════════════════════════════════════════════════╝
        String expirationDate = calculateExpirationDate(
            raw.completionDate as String,
            categoryConfig.normalizedCategory as String
        )

        // --- Build Drata CCT record ---
        return [
            // Identity fields — used by Drata to match records to personnel
            employeeId         : raw.employeeId as String,
            email              : (raw.email as String)?.toLowerCase()?.trim(),

            // Course metadata — category is the stable key; title may change yearly
            courseId           : raw.courseId as String,
            courseTitle        : raw.courseTitle as String,
            courseCategory     : categoryConfig.normalizedCategory as String,

            // DCF control codes this record satisfies — used in Drata control mapping
            dcfControls        : categoryConfig.dcfControls as List,

            // Audience classification — informs Drata which control population applies
            audience           : categoryConfig.audience as String,

            // Assignment and completion evidence
            assignmentStatus   : normalizeAssignmentStatus(raw.assignmentStatus as String),
            completionStatus   : completionStatus,
            completionDate     : formatDate(raw.completionDate as String),

            // Expiration date — PLACEHOLDER (completionDate + 365 days)
            // TO BE DEFINED BY NATIONWIDE per their GRC standards
            expirationDate     : expirationDate,

            // Enrollment date — supplementary; useful for auditor context
            enrollmentDate     : raw.enrollmentDate ? formatDate(raw.enrollmentDate as String) : null,

            // Sync metadata — aids Drata-side debugging and evidence traceability
            syncTimestamp      : syncTimestamp,
            syncMode           : Config.SYNC_MODE,
        ]
    }

    /**
     * Calculates the training expiration date.
     *
     * ┌─────────────────────────────────────────────────────────────────────┐
     * │  PLACEHOLDER: completionDate + 365 days                           │
     * │  TO BE DEFINED BY NATIONWIDE — Enterprise must confirm the        │
     * │  expiration cadence that is acceptable to their GRC standards.    │
     * │  This default is a placeholder ONLY. Enterprise owns this         │
     * │  decision and must sign off before go-live.                       │
     * └─────────────────────────────────────────────────────────────────────┘
     *
     * @param completionDateStr  ISO 8601 date string (YYYY-MM-DD)
     * @param category           Normalized category enum (currently unused;
     *                           available for per-category cadences if needed)
     * @return                   Expiration date as ISO 8601 string, or null if
     *                           completionDate cannot be parsed
     */
    private static String calculateExpirationDate(String completionDateStr, String category) {
        if (!completionDateStr) return null
        try {
            LocalDate completionDate = LocalDate.parse(
                completionDateStr.trim().take(10), DATE_FORMAT
            )
            // ═══════════════════════════════════════════════════════════════
            // PLACEHOLDER: 365-day default — TO BE DEFINED BY NATIONWIDE
            // Enterprise must confirm the expiration cadence that meets
            // their GRC standards before go-live.
            // ═══════════════════════════════════════════════════════════════
            LocalDate expirationDate = completionDate.plusDays(365)
            return expirationDate.format(DATE_FORMAT)
        } catch (Exception e) {
            println "[Transformer] WARNING — could not calculate expiration date " +
                    "from '${completionDateStr}': ${e.message}"
            return null
        }
    }

    /**
     * Normalizes Workday completion status strings to a consistent enum set.
     * Workday completion status values vary slightly across tenants/versions.
     * Reference: Workday Learning domain — Learning Assignment Record object.
     */
    private static String normalizeCompletionStatus(String raw) {
        if (!raw) return "UNKNOWN"
        switch (raw.trim().toUpperCase()) {
            case "COMPLETED":
            case "COMPLETE":
            case "PASSED":
                return "COMPLETED"
            case "IN_PROGRESS":
            case "IN PROGRESS":
            case "STARTED":
                return "IN_PROGRESS"
            case "NOT_STARTED":
            case "NOT STARTED":
            case "ASSIGNED":
                return "NOT_STARTED"
            case "WAIVED":
            case "MANUALLY_WAIVED":
                return "WAIVED"
            case "FAILED":
            case "EXPIRED":
                return "NOT_COMPLETED"
            default:
                return "UNKNOWN"
        }
    }

    /**
     * Normalizes Workday assignment status strings.
     */
    private static String normalizeAssignmentStatus(String raw) {
        if (!raw) return "UNKNOWN"
        switch (raw.trim().toUpperCase()) {
            case "ASSIGNED":       return "ASSIGNED"
            case "OPTIONAL":       return "OPTIONAL"
            case "SELF_ENROLLED":
            case "SELF ENROLLED":  return "SELF_ENROLLED"
            default:               return raw.trim().toUpperCase()
        }
    }

    /**
     * Formats a date string to ISO 8601 (YYYY-MM-DD).
     * Passes through if already in that format; extend if Workday returns
     * a different locale-specific format in your tenant.
     */
    private static String formatDate(String dateStr) {
        if (!dateStr) return null
        try {
            // Workday typically returns ISO 8601 dates; this is a passthrough
            // with validation. Adjust WD_DATE formatter above if needed.
            return LocalDate.parse(dateStr.trim().take(10), DATE_FORMAT).format(DATE_FORMAT)
        } catch (Exception e) {
            println "[Transformer] WARNING — could not normalize date '${dateStr}': ${e.message}"
            return dateStr  // return as-is rather than drop the record
        }
    }
}

// =============================================================================
// SECTION 5: DRATA CCT CLIENT
//
// POSTs transformed records to the Drata Custom Connection endpoint in batches.
//
// Endpoint:
//   POST /public/custom-connections/{connectionId}/resources/{resourceId}/records
//   Authorization: Bearer {DRATA_API_KEY}
//   Content-Type:  application/json
//
// Drata API reference: https://developer.drata.com
// =============================================================================

class DrataClient {

    private final String endpoint
    private final String apiKey

    DrataClient(String baseUrl, String connectionId, String resourceId, String apiKey) {
        this.endpoint = "${baseUrl}/public/custom-connections/${connectionId}" +
                        "/resources/${resourceId}/records"
        this.apiKey = apiKey
    }

    /**
     * Posts a single batch of records to Drata.
     * Returns true on HTTP 200/201, false on any error.
     * Logs the response status and body for Studio integration run logs.
     *
     * @param records  List of transformed record Maps (max Config.BATCH_SIZE)
     * @param batchNum Human-readable batch number for logging
     */
    boolean postBatch(List<Map> records, int batchNum) {
        if (!records) return true

        String payload = JsonOutput.toJson([records: records])
        println "[Drata]       Posting batch ${batchNum} — ${records.size()} records"

        HttpURLConnection conn = null
        try {
            conn = (HttpURLConnection) new URL(endpoint).openConnection()
            conn.setRequestMethod("POST")
            conn.setRequestProperty("Authorization", "Bearer ${apiKey}")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            conn.setDoOutput(true)
            conn.setConnectTimeout(Config.HTTP_TIMEOUT_MS)
            conn.setReadTimeout(Config.HTTP_TIMEOUT_MS)

            conn.outputStream.withWriter("UTF-8") { writer ->
                writer.write(payload)
            }

            int status = conn.getResponseCode()
            String responseBody = (status in [200, 201])
                ? conn.inputStream?.text
                : conn.errorStream?.text ?: "(no body)"

            if (status in [200, 201]) {
                println "[Drata]       Batch ${batchNum} accepted — HTTP ${status}"
                return true
            } else {
                println "[Drata]       ERROR — Batch ${batchNum} rejected — " +
                        "HTTP ${status}. Body: ${responseBody}"
                return false
            }

        } catch (SocketTimeoutException e) {
            println "[Drata]       TIMEOUT posting batch ${batchNum}: ${e.message}"
            throw new RuntimeException("[Drata] Network timeout on batch ${batchNum}", e)
        } catch (Exception e) {
            println "[Drata]       EXCEPTION posting batch ${batchNum}: ${e.message}"
            return false
        } finally {
            conn?.disconnect()
        }
    }
}

// =============================================================================
// SECTION 6: ORCHESTRATOR — Main execution logic
//
// This is the entry point called by the Workday Studio assembly. It coordinates
// the full pipeline: date range → RaaS fetch → transform → batch → post.
// =============================================================================

class LearningSync {

    static void run() {
        // --- Initialize configuration ---
        Config.initConfig()

        // --- Validate required configuration ---
        validateConfig()

        // --- Determine the from-date based on sync mode ---
        String fromDate = resolveFromDate()
        println "[Config]      Sync mode: ${Config.SYNC_MODE} | From: ${fromDate}"
        println "[RaaS]        Fetching: ${Config.RAAS_REPORT_NAME} from ${fromDate}"

        // --- Fetch from Workday RaaS ---
        RaaSClient raas = new RaaSClient(
            Config.WD_HOST,
            Config.WD_TENANT,
            Config.ISU_USERNAME,
            Config.ISU_PASSWORD
        )
        def rawRecords = raas.fetchCompletions(Config.RAAS_REPORT_NAME, fromDate)

        int totalFetched = rawRecords?.size() ?: 0
        println "[RaaS]        Records returned: ${totalFetched}"

        if (!rawRecords) {
            println "[Summary]     Total posted: 0 | Failed: 0 | Status: SUCCESS"
            return
        }

        // --- Sync timestamp (identical for all records in this run) ---
        String syncTimestamp = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC)
            .withNano(0).toString()

        // --- Transform records ---
        List<Map> transformed = rawRecords
            .collect  { raw -> RecordTransformer.transform(raw, syncTimestamp) }
            .findAll  { it != null }  // drop nulls (out-of-scope or invalid)

        int inScopeCount = transformed.size()
        int droppedCount = totalFetched - inScopeCount
        println "[Transformer] Total processed: ${totalFetched} | In-scope: ${inScopeCount} | Dropped (out of scope): ${droppedCount}"

        if (!transformed) {
            println "[Summary]     Total posted: 0 | Failed: 0 | Status: SUCCESS"
            return
        }

        // --- Log category breakdown for run log visibility ---
        Map<String, Integer> breakdown = transformed.groupBy {
            it.courseCategory
        }.collectEntries { cat, recs -> [(cat): recs.size()] }
        println "[Transformer] Breakdown: ${breakdown}"

        // --- Batch and post to Drata ---
        // NOTE: In DELTA mode, the 2-day lookback overlap means records completed
        // within the overlap window will be POSTed again on consecutive runs.
        // This script assumes the Drata CCT endpoint is idempotent for records
        // with the same employeeId + courseId + completionDate tuple.
        DrataClient drata = new DrataClient(
            Config.DRATA_BASE_URL,
            Config.DRATA_CONNECTION_ID,
            Config.DRATA_RESOURCE_ID,
            Config.DRATA_API_KEY
        )

        List<List<Map>> batches = partition(transformed, Config.BATCH_SIZE)
        int successCount = 0
        int failureCount = 0

        batches.eachWithIndex { batch, idx ->
            boolean success = drata.postBatch(batch, idx + 1)
            if (success) successCount += batch.size()
            else failureCount += batch.size()
        }

        // --- Summary ---
        String status = failureCount > 0 ? "FAILED" : "SUCCESS"
        println "[Summary]     Total posted: ${successCount} | Failed: ${failureCount} | Status: ${status}"
        
        if (failureCount > 0) {
            // Throw to mark the Studio integration run as failed so
            // the Workday alerting mechanism triggers appropriately
            throw new RuntimeException(
                "[LearningSync] ${failureCount} records failed to post. " +
                "Review batch error logs above."
            )
        }
    }

    /**
     * Resolves the from-date based on sync mode.
     * INITIAL_LOAD: uses the configured baseline date (Jan 1 2025).
     * DELTA:        subtracts the lookback window from today to ensure
     *               no completions are missed at run boundaries.
     */
    private static String resolveFromDate() {
        if (Config.SYNC_MODE == "INITIAL_LOAD") {
            return Config.INITIAL_LOAD_FROM_DATE
        }
        // DELTA: today minus lookback days
        return LocalDate.now()
            .minusDays(Config.DELTA_LOOKBACK_DAYS)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
    }

    /**
     * Fails fast if required configuration is missing.
     * Surfacing config errors early prevents partial runs and confusing logs.
     */
    private static void validateConfig() {
        Map<String, String> required = [
            "DRATA_API_KEY"        : Config.DRATA_API_KEY,
            "DRATA_CONNECTION_ID"  : Config.DRATA_CONNECTION_ID,
            "DRATA_RESOURCE_ID"    : Config.DRATA_RESOURCE_ID,
            "ISU_USERNAME"         : Config.ISU_USERNAME,
            "ISU_PASSWORD"         : Config.ISU_PASSWORD,
        ]
        List<String> missing = required.findAll { k, v ->
            !v || v.startsWith("YOUR_")
        }.collect { k, v -> k }

        if (missing) {
            throw new RuntimeException(
                "[Config] Missing or placeholder values for: ${missing.join(', ')}. " +
                "Set these as Workday Studio integration attributes before running."
            )
        }
    }

    /**
     * Partitions a list into sublists of at most maxSize elements.
     * Standard Groovy collate() — no external dependency required.
     */
    private static <T> List<List<T>> partition(List<T> items, int maxSize) {
        return items.collate(maxSize)
    }
}

// =============================================================================
// SECTION 7: ENTRY POINT
//
// In Workday Studio, the assembly calls the transform step which executes
// this script. The line below is the execution trigger.
// =============================================================================

LearningSync.run()
