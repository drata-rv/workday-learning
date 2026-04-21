# Workday Report Setup Guide
## Enterprise — Learning Completions RaaS Report

---

## What needs to be built in Workday

A single Advanced Custom Report exposed as a web service. This report is
the data source for the integration. It does not need to be complex — it
is a flat extraction of Learning Assignment Records filtered to the in-scope
course categories.

---

## Step 1: Create the Custom Report

1. In Workday, search for **Create Custom Report**
2. Set the following:
   - **Report Name:** `Drata_Learning_Completions_Report`
   - **Report Type:** `Advanced` (required for web service exposure)
   - **Data Source:** `Learning Assignment Records`
   - Check **Enable As Web Service**
3. Click OK

---

## Step 2: Add Report Columns

Add the following columns. Set the **XML Alias** on each column exactly as
shown — the integration script reads fields by these alias names.

| Column (Workday field path)                        | XML Alias         |
|----------------------------------------------------|-------------------|
| Worker > Employee ID                               | `employeeId`      |
| Worker > Work Email Address > Email Address        | `email`           |
| Learning Course > Course ID                        | `courseId`        |
| Learning Course > Course Name                      | `courseTitle`     |
| Learning Course > Category                         | `courseCategory`  |
| Learning Assignment Record > Assignment Status     | `assignmentStatus`|
| Learning Assignment Record > Completion Status     | `completionStatus`|
| Learning Assignment Record > Completion Date       | `completionDate`  |
| Learning Assignment Record > Enrollment Date       | `enrollmentDate`  |

---

## Step 3: Add a Date Prompt

This allows the integration to request only completions on or after a
given date (used for both INITIAL_LOAD and DELTA sync modes).

1. Go to the **Prompts** tab
2. Add a prompt on **Learning Assignment Record > Completion Date**
3. Set the **Prompt Qualifier** to `Prompt #1`
4. Set the **Comparison Type** to `Greater Than or Equal To`
5. Set the **Prompt Name** to `completedDate_after`
   (this name must match exactly what the script passes in the URL)
6. Check **Required Prompt** — the script always supplies this value

---

## Step 4: Share with the ISU

1. Go to the **Share** tab
2. Add the Integration System User (ISU) that will run this report
3. Grant **View** access

---

## Step 5: Get the RaaS URL

After saving the report:
1. Open the report
2. Click **Report Web Service URLs** (gear icon or related actions)
3. Copy the **JSON** URL

It will look like:
```
https://wd2-impl-services1.workday.com/ccx/service/customreport2/enterprise/{isuUsername}/Drata_Learning_Completions_Report?format=json
```

This base URL is already constructed by the script from the Config values.
The `completedDate_after` parameter is appended by the script at runtime.

---

## Step 6: Test the Report Manually

Before wiring up the Studio assembly, validate the report by calling it
directly in a browser or Postman:

```
GET https://wd2-impl-services1.workday.com/ccx/service/customreport2/enterprise/{isuUsername}/Drata_Learning_Completions_Report?format=json&completedDate_after=2025-01-01
Authorization: Basic {base64(isuUsername:isuPassword)}
```

Confirm:
- Response is valid JSON
- `Report_Entry` array contains records
- Field names match the XML Aliases in the table above
- `courseCategory` values match the strings in the CourseCategoryMap in the script
  (if they differ, update the map — do not modify the report)

---

## ISU Security Group Requirements

The ISU needs the following Workday domain security policy permissions:

| Domain                              | Access Level |
|-------------------------------------|--------------|
| Learning Course Completion Data     | View         |
| Learning Assignment Records         | View         |
| Worker Data: All Worker Data        | View         |
| Worker Data: Work Contact Information| View        |

Configure via: **Maintain Permissions for Security Group** in Workday.

---

## Notes

- The report must remain owned by the ISU (not a named user) to prevent
  the RaaS URL from changing when employees leave or change roles.
  Reference: Workday community known issue with report owner changes.
- Workday RaaS has a 2GB response size limit. For 27,000 Enterprise
  personnel, the initial load response will be well within this limit
  (typical record size ~500 bytes × 27,000 = ~13MB).
- If the response times out on the initial load, add a secondary prompt
  on Completion Date for an upper bound and run in two date-range batches.
