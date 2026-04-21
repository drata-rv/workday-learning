# Drata CCT Payload Schema — Workday Learning Integration
## Enterprise

---

## Overview

This document defines the JSON payload schema posted to Drata's Custom
Connection endpoint (CCT). Because Drata's CCT accepts a flexible schema,
this shape was designed specifically for this integration and must be
configured in the Drata connection settings before go-live.

**Drata team action required:** configure the Custom Connection resource
to expect the fields below and map them to the appropriate DCF control
evidence requirements.

---

## Endpoint
This is created through the Drata Custom Connections panel.

```
POST https://public-api.drata.com/public/custom-connections/{connectionId}/resources/{resourceId}/records
Authorization: Bearer {DRATA_API_KEY}
Content-Type: application/json
```

---

## Request Body

```json
{
  "records": [
    {
      "employeeId":        "NW123456",
      "email":             "jane.doe@enterprise.com",
      "courseId":          "WD-LEARN-0042",
      "courseTitle":       "Protect the Protectors 2025",
      "courseCategory":    "SECURITY_AWARENESS",
      "dcfControls":       ["DCF-36"],
      "audience":          "ALL_PERSONNEL",
      "assignmentStatus":  "ASSIGNED",
      "completionStatus":  "COMPLETED",
      "completionDate":    "2025-10-15",
      "expirationDate":    "2026-10-15",
      "enrollmentDate":    "2025-09-01",
      "syncTimestamp":     "2026-03-11T10:00:00Z",
      "syncMode":          "INITIAL_LOAD"
    }
  ]
}
```

---

## Field Reference

| Field             | Type            | Required | Description |
|-------------------|-----------------|----------|-------------|
| `employeeId`      | string          | no       | Enterprise employee ID from Workday |
| `email`           | string          | Yes      | Work email — primary key for Drata personnel matching |
| `courseId`        | string          | No       | Workday course identifier |
| `courseTitle`     | string          | No       | Course display name — informational only; DCF mapping uses `courseCategory` |
| `courseCategory`  | string (enum)   | Yes      | Normalized category — stable across course name changes (see enum below) |
| `dcfControls`     | array of string | Yes      | DCF controls this record satisfies |
| `audience`        | string (enum)   | Yes      | Intended population — used by Drata for control scoping |
| `assignmentStatus`| string (enum)   | No       | Whether course was required or self-enrolled |
| `completionStatus`| string (enum)   | Yes      | Terminal completion state |
| `completionDate`  | string (ISO 8601)| Yes     | Date employee completed the course (YYYY-MM-DD) |
| `expirationDate`  | string (ISO 8601)| Yes     | **PLACEHOLDER:** `completionDate + 365 days` — **TO BE DEFINED BY NATIONWIDE** per their GRC standards |
| `enrollmentDate`  | string (ISO 8601)| No      | Date employee was enrolled or assigned |
| `syncTimestamp`   | string (ISO 8601)| Yes     | UTC timestamp of this sync run — for Drata audit trail |
| `syncMode`        | string (enum)    | Yes     | `INITIAL_LOAD` or `DELTA` |

---

## Enum Values

### `courseCategory`
| Value                    | DCF Controls        | Audience |
|--------------------------|---------------------|----------|
| `SECURITY_AWARENESS`     | DCF-36              | ALL_PERSONNEL |
| `HIPAA_AWARENESS`        | DCF-196             | PERSONNEL_WITH_ACCESS_TO_HIPAA_DATA |
| `SECURE_CODE_DEVELOPMENT`| DCF-312             | DEVELOPERS_ENGINEERS |
| `PRIVACY_TRAINING`       | DCF-746             | ALL_PERSONNEL |
| `INCIDENT_RESPONSE`      | DCF-516             | IR_DESIGNATED_PERSONNEL |
| `ROLE_BASED_SECURITY`    | DCF-826             | SECURITY_ROLE_PERSONNEL |


### `completionStatus`
| Value           | Meaning |
|-----------------|---------|
| `COMPLETED`     | Employee has fully completed the course — satisfies control evidence |
| `IN_PROGRESS`   | In progress — does not satisfy evidence requirement |
| `NOT_STARTED`   | Assigned but not begun |
| `WAIVED`        | Manually waived — does not satisfy evidence requirement |
| `NOT_COMPLETED` | Failed or expired attempt |
| `UNKNOWN`       | Status could not be mapped — review source data |

### `assignmentStatus`
| Value          | Meaning |
|----------------|---------|
| `ASSIGNED`     | Required assignment |
| `OPTIONAL`     | Optional/elective |
| `SELF_ENROLLED`| Employee self-enrolled |

---

## Expiration Date Logic

> ⚠️ **PLACEHOLDER — TO BE DEFINED BY NATIONWIDE**
>
> The current default is `completionDate + 365 days`. This is a placeholder only.
> Enterprise must confirm the expiration cadence that is acceptable to their GRC
> standards before go-live. This could be:
> - 365 days (current default)
> - 14 months
> - A per-category cadence (different cadences for different DCF controls)
>
> **Enterprise owns this decision.** Update `calculateExpirationDate()` in the
> Workday script once the rule is confirmed.

```
expirationDate = completionDate + 365 days   (PLACEHOLDER — TO BE DEFINED BY NATIONWIDE)
```

This is calculated by the Workday script, not pulled from Workday natively.
The calculation is fully under Enterprise's control and can be adjusted
per course category if a non-annual cadence applies.

If a course is reassigned and completed before the prior expiration date,
the new record is posted with a new `completionDate` and `expirationDate`.
Drata will update the evidence accordingly.
The early renewal is not an error condition.

---

## Notes

- `email` is the primary join key between Workday Learning records and
  Drata personnel. It must match the email in Enterprise's IDP sync exactly.
- `courseTitle` is informational. DCF control mapping is keyed on
  `courseCategory`. Course titles may change year-to-year without any
  impact on the integration or evidence validity.
- Records with `completionStatus` other than `COMPLETED` are posted as-is.
  Drata uses the status to determine pass/fail on the automated test;
  incomplete records contribute to the evidence picture and are expected.
