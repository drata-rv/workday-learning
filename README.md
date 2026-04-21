# Workday Learning to Drata evidence integration

## Overview

This project is a Workday Studio integration script designed to extract training completion records from Workday Learning and automatically post them as compliance evidence to Drata via their Custom Connection (CCT) API.

The purpose of this script is to eliminate manual evidence uploads for routine compliance training. It extracts course completions, filters them down strictly to required compliance controls, and normalizes the data to match Drata's data schema.

## Scope

This script only processes completions for the following six training categories. All other Workday training records are intentionally ignored.

* Security Awareness Training (DCF-36)
* HIPAA Awareness Training (DCF-196)
* Secure Code Development (DCF-312)
* Privacy Training (DCF-746)
* Incident Response Training (DCF-516)
* Role-Based Security Training (DCF-826)

## Execution Environment

The execution logic resides in `EnterpriseLearningSync.groovy`. This script evaluates inside a Workday Studio assembly.

To function properly, it relies on:
1. Workday Reports-as-a-Service (RaaS) providing a JSON export of Learning Assignment Records.
2. Safe injection of Workday integration attributes (credentials are retrieved dynamically rather than hardcoded).
3. Base Java and Groovy utilities (`groovy.json`, `java.net`, `java.time`) to avoid external dependency graphs.

## Sync Modes

The integration supports two execution modes:

* **INITIAL_LOAD**: Pulls all records from a fixed baseline date (e.g., January 1, 2025) forward to establish the initial evidence ledger in Drata. Run this once before go-live.
* **DELTA**: Designed to run automatically on a daily schedule. It queries Workday for records completed within a configurable lookback window, implementing overlap to ensure edge-case completions are not missed.

## Required Configuration

These values must be securely provided through Workday Studio integration attributes prior to execution. If any are missing, the script throws an exception and halts immediately.

* `DRATA_API_KEY`: API token scoped to the targeted Custom Connection.
* `DRATA_CONNECTION_ID`: The unique identifier established in Drata.
* `DRATA_RESOURCE_ID`: The custom record type identifier in Drata.
* `ISU_USERNAME`: Workday Integration System User (ISU) with permissions to read the Learning domain security policies.
* `ISU_PASSWORD`: The ISU authentication credential.

## Important Note on Expiration Date

Drata requires an expiration date for training evidence to effectively manage and flag expiring compliance requirements. Because a codified, GRC-approved expiration cadence is pending final sign-off, the script currently defaults to `completionDate + 365 days` for every record to satisfy the payload schema requirement. **This logic must be replaced with the confirmed calculation rules before production go-live.**

## File Reference

* `EnterpriseLearningSync.groovy`: The core integration processing pipeline.
* `SPEC_workday_drata_learning.md`: The logical specification translating business rules to Drata structures.
* `PAYLOAD_SCHEMA.md`: Data schematic ensuring Drata expects the correct format.
* `WORKDAY_REPORT_SETUP.md`: Explicit instructions for the Workday team to build the requisite RaaS custom report.
* `REVIEW_FIXES_MARCH_2026.md`: Record of design corrections implemented from the architectural code review.
