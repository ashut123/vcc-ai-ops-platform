# VCC (Voice Call Completion) — Technical & Functional Documentation

Technical Architecture, Call Flow & Functional Documentation
Covering: Platform Overview - System Architecture - Voicemail (VM), Voicenote (VN) & Missed Call Alert (MCA) Services - Subscription Flows (SMS, USSD, Web, IVR) - Rule Engine, HLR & Charging Integration - Voicemail Recording Flow

Document prepared for internal knowledge-base / RAG reference use.

## 1. Introduction to VCC (Voice Call Completion)

VCC stands for Voice Call Completion. It is a telecom value-added service (VAS) platform that is invoked whenever a call cannot be completed in the normal way — that is, when the called party (B-party) is unreachable, switched off, out of network coverage, or does not answer the call. Instead of the calling party (A-party) simply hearing a network-level failure announcement such as "switched off" or "not reachable," the call is redirected into the VCC platform, which engages the caller with an interactive voice prompt and offers a set of value-added services built around that missed interaction.

The VCC platform is built around three core subscriber-facing services:

- **Voicemail (VM):** Allows a B-party subscriber to receive and store voice messages left by callers when the subscriber could not be reached, and to retrieve them later.
- **Voicenote (VN):** Allows subscribers to record and retrieve longer voice recordings, following the same recording/retrieval mechanism as voicemail. Voicemail and Voicenote are distinguished by recording length (see Section 4).
- **Missed Call Alert (MCA):** Notifies a subscriber about calls that were missed while they were unreachable/switched off, so the subscriber is made aware of the attempted contact even without a voice message being left.

All three services share a common underlying platform: call signalling is handled by the TeleSwitch component, subscription management is handled by a Rule Engine integrated with HLR (Home Location Register) and Charging systems, and subscriber interaction (subscribe/unsubscribe/help) is exposed through multiple channels — SMS, USSD, Web, and IVR.

### 1.1 Platform Capability Summary

The Voice Call Completion (VCC) Platform enables mobile operators to improve call completion rates when the "B" party (the called subscriber) is unable to answer a call. The platform supports the following three subscriber-facing services:

- Voicemail (VM)
- Voicenote (VN)
- Missed Call Alert (MCA)

When the called party is unavailable — due to being busy, out of coverage, unreachable, or having switched off the device — the network forwards the call to the VCC Platform.

The platform's Rule Engine then determines the appropriate action to take based on:

- Network criteria
- Default operator configurations
- Subscriber preferences

Depending on this evaluation, the Rule Engine can trigger actions such as sending a missed call alert, recording a voice message, or issuing a reachability notification to the calling party.

### 1.2 Purpose of this Document

This document consolidates the end-to-end architecture, call flow, and subscription workflow of the VCC platform. It is intended to serve as a structured knowledge base describing: (a) the system components and how they interconnect, (b) how a subscriber subscribes to VM/VN/MCA through each supported interface, and (c) how the Voicemail feature specifically operates from call arrival to message recording and storage. Subsequent sections covering the Voicenote recording flow and the detailed MCA flow are noted as pending additions (see Section 9).

## 2. System Architecture Overview

The VCC system architecture shows the interconnection between the telecom-side network elements (MSC, SMSC, USSD Gateway), the VCC platform components (TeleSwitch, ESL, Recording War, Rule Engine, Database, IVR War, MCA Handler, Delivery Engine), and the business-support systems (Telemune HLR, HLR, Telemune Charging, Charging Gateway).

### 2.1 Logical Architecture — Layered / Enterprise View

The platform can be viewed as a layered, enterprise-style architecture, grouping components by their functional tier, with the Rule Engine as the central orchestration hub:

- **Telecom Network Layer (originating network elements):** MSC (Mobile Switching Centre), SMSC (SMS Centre), USSD Gateway (Network USSD GW).
- **Access & Signalling Layer (channel gateways, switching & subscriber-facing interfaces):** TeleSwitch (Voice softswitch / SIP), Plivo (call / media bridge), ESL (Event Socket Layer), SMS Gateway (inbound / outbound SMS), USSD Server (session handler), USSD XML Parser (*123# menu / SCEDB), Web Portal (client subscription UI), XML Parser (retrieval IVR prompts / SCEDB), IVR War (IVR subscription / retrieval), Unip SMS (SMS normalisation layer), USSD API (bridge to Rule Engine).
- **VCC Core Application Layer (call handling, orchestration & business logic):** Recording War (VM / VN recorder), MCA Handler (missed-call event processor), Delivery Engine (message delivery orchestration), Rule Engine (flag-up / charging / persistence — central subscription orchestrator), VCC Admin (config & rule management).
- **Data Layer (persistent storage):** Central Database — vcc_subscription_master, vcc_auth_user, vcc_mailbox_log, mca_call_detail, lbs_template, gmat_msg_store.
- **Business Support Systems (BSS) — network HLR & charging integration:** Telemune HLR (flag-up request handler), HLR (network Home Location Register), Telemune Charging (charging request handler), Charging Gateway (billing / rating platform).

### 2.2 Component Description

| Component | Role / Description |
|---|---|
| MSC | Mobile Switching Centre. Originates the call towards the VCC platform (via TeleSwitch) when the B-party is unreachable, using a SIP INVITE. |
| TeleSwitch | The core call-handling softswitch of the VCC platform. Built on an open-source/free switch base, customized ("TeleSwitch") to receive calls from the MSC, play IVR prompts, and route calls to shortcode-based service logic (voicemail, voicenote, MCA) defined in public.xml. |
| Plivo | Telephony/communication interface used alongside TeleSwitch for call handling and signalling interoperability; also used in the Voicemail/Voicenote retrieval (IVR) call path between TeleSwitch and the XML Parser. |
| ESL | Event Socket Layer/Library interface used by TeleSwitch to notify and hand off events (e.g., a completed recording) to backend applications such as the Recording War application. |
| Recording War | Backend application responsible for handling voice recording sessions — it verifies subscriber eligibility (subscription profile), manages the recording session, and persists recording metadata (file name, date, duration) to the database. It also acts as the first checkpoint for missed-call handling: if the B-party is not a Voicemail subscriber, it forwards the call onward to the MCA Handler instead. |
| Mca Handler | Component responsible for processing and handling Missed Call Alert events. Inserts missed-call details into mca_call_detail, sends a test message via the SMS Gateway, and hands off to Unip SMS for templated notification delivery. |
| XML Parser | Parses XML-based configuration/response data exchanged with the IVR War and other components; drives the Voicemail/Voicenote retrieval IVR prompts using XML menu definitions stored in SCEDB. |
| IVR War | Application handling Interactive Voice Response logic for the platform, including IVR-based subscription flows. |
| Database | Central data store for the platform. Holds subscription, subscriber authentication, mailbox log, and messaging tables used across all services and interfaces. |
| Delivery Engine | Responsible for delivering service-related content/notifications (e.g., message delivery) originating from the database layer. |
| VCC Admin | Administrative interface for managing platform configuration, rules, and subscriber data. |
| Rules (Rule Engine) | The central orchestration engine for subscription management. Coordinates HLR flag-up, charging, and subscription persistence across all interfaces (SMS, USSD, Web, IVR). |
| Telemune HLR | Telemune's own HLR-facing component that interfaces with the Rule Engine on one side and the network HLR on the other, to "flag up" (enable) a service against a subscriber's profile. |
| HLR | Home Location Register — the network element (client-side) that holds the subscriber's service profile and confirms activation/flag-up of VM/VN/MCA services. |
| Telemune Charging | Telemune's charging-facing component that the Rule Engine invokes after successful HLR flag-up, to initiate the charging request for the relevant service. |
| Charging Gw | Charging Gateway — the network/billing element that actually applies the charge for the subscribed service and returns success/failure to Telemune Charging. |
| Ussd Gw | USSD Gateway — receives USSD session requests originating from the subscriber's handset via the network. |
| Ussd Server | Receives the USSD request from the USSD Gateway and initiates the XML-driven USSD menu flow. |
| Ussd Xml Parser | Parses the USSD menu XML (stored in SCEDB) to render options such as Subscribe / Unsubscribe / Help to the subscriber at each USSD menu step. |
| Ussd Api | API layer that bridges the USSD flow to the Rule Engine for subscription processing. |
| SMSC | Short Message Service Centre — the network element that delivers inbound subscription SMS (e.g., "SUBSCRIBEMCA", "SUBSCRIBEVM") to the SMS Gateway, and delivers outbound confirmation SMS to subscribers. |
| Sms Gw | SMS Gateway — receives subscription requests from the SMSC and forwards them (after parameter setting) to Unip SMS; also fetches and sends outbound confirmation messages to subscribers. |
| Unip Sms | Intermediate SMS processing component that sets/normalizes request parameters and forwards the subscription request to the Rule Engine; also fetches subscriber numbers and message templates for outbound delivery. |

## 3. Incoming Call Handling and Shortcode Routing

When a subscriber (B-party) is unreachable — switched off, out of coverage, or not answering — the MSC redirects the call to the VCC platform's TeleSwitch component using a SIP INVITE. TeleSwitch is effectively a customized, carrier-grade softswitch derived from a free/open-source switch platform, adapted specifically to host the VCC call-handling logic.

Within TeleSwitch's configuration file, public.xml, dedicated shortcodes (dial extensions/routes) are defined for each of the three services: Voicemail, Voicenote, and Missed Call Alert. Every redirected call is matched against these shortcodes, and the corresponding service logic (prompt playback, recording, or alert generation) is triggered.

- **Voicemail shortcode** — routes the call into the voicemail recording/retrieval flow.
- **Voicenote shortcode** — routes the call into the voicenote recording/retrieval flow.
- **Missed Call Alert (MCA) shortcode** — routes the call into the missed-call notification flow.

Each of the three services independently supports both a recording function and a retrieval function (i.e., Voicemail Recording / Voicemail Retrieval, and Voicenote Recording / Voicenote Retrieval). This document currently details the Voicemail Recording flow in Section 7; the remaining recording/retrieval flows are planned for a future revision (see Section 9).

## 4. Services Offered by the VCC Platform

### 4.1 Voicemail (VM) and Voicenote (VN) — Recording-Length Distinction

Voicemail and Voicenote are the platform's two voice-recording services. They share the same shortcode-based routing, recording, and retrieval architecture. **The distinction between them is determined solely by the length of the recording:**

- A recording of **up to and including 30 seconds** is treated as **Voicemail (VM)**.
- A recording **longer than 30 seconds** is treated as **Voicenote (VN)**.

In other words, 30 seconds is the boundary between the two services: short messages are classified as Voicemail, and anything exceeding 30 seconds is classified as Voicenote. The underlying call-handling and storage architecture is otherwise identical for both.

The Voice Mail Service allows subscribers to receive voice messages when they cannot answer incoming calls. Instead of the caller hearing generic failure announcements such as "switched off", "not reachable", or experiencing repeated call failures, the call is redirected to the VCC Platform, where the caller is prompted to leave a voice message for the subscriber.

### 4.2 Missed Call Alert (MCA)

The Missed Call Alert (MCA) service informs a subscriber (the "B-party") about call attempts made while their device was:

- Powered off
- Out of network coverage
- Unreachable due to network conditions

Functionally: when A-party calls B-party and B-party's number is switched off/unreachable, no voice message is recorded for MCA — instead, once B-party's device reconnects to the network, the VCC Platform automatically sends an SMS alert summarizing the missed call(s).

#### 4.2.1 'B'-Party Notification — Missed Call Notification

The subscriber (B-party) receives a missed-call SMS notification of the form:

"Dear Customer, You have 1 missed call from +91xxxxxx at 03-12-2025 11:32:20."

Supported notification formats include:

- One SMS per missed call
- One SMS summarizing multiple calls from the same caller
- One SMS summarizing calls from multiple callers

This ensures timely and clear communication of missed-call activity to the subscriber.

#### 4.2.2 Missed Call Alert — Detailed Call Flow

When a call intended for MCA lands on the platform, it is processed as follows:

1. The call lands on the VCC platform's TeleSwitch component (redirected from the MSC as described in Section 3).
2. From TeleSwitch, the call event is passed via ESL to the Recording War application.
3. Recording War checks the subscriber's profile: if the subscriber is not subscribed to Voicemail, the call is forwarded onward to the MCA Call Handler and is treated as a Missed Call Alert event rather than a voicemail recording attempt.
4. The MCA Handler inserts a record of the missed call into the mca_call_detail table.
5. The MCA Handler connects to the SMS Gateway and first sends a test message to the user to verify deliverability.
6. Once the test-message response is received back at the MCA Handler (confirming the channel is reachable), the flow proceeds to Unip SMS.
7. Unip SMS composes the actual missed-call notification using the appropriate message template, and inserts it into the gmat_msg_store table.
8. The SMS Gateway fetches the message from gmat_msg_store, sends it to the subscriber (e.g., the missed-call notification shown in Section 4.2.1), and then deletes the entry from gmat_msg_store once delivered.

Note: The MCA flow re-uses the Recording War component as a first checkpoint: if a caller does not actually record a voicemail (i.e., the B-party is not a voicemail subscriber), the same call event is redirected into the MCA pipeline rather than the voicemail recording pipeline.

#### 4.2.3 GAMBIA-SPECIFIC: MCA / SMS Call Flow

> **Site scope: this section describes the MCA / SMS call flow as implemented for the Gambia (Qcell-Gambia) deployment specifically. It is NOT the flow used by Expresso or Qcell-SL — those sites follow the generic MCA flow in Section 4.2.2 above. Do not apply the steps below to any site other than Gambia.**

1. The call lands on TeleSwitch.
2. TeleSwitch passes the call to `callcontrol.js`, which hands off to `McaCallHandler` — Gambia's specific implementation of the MCA Call Handler role described generically in Section 4.2.2 (same architectural role, Gambia-specific component naming).
3. A-party calls B-party. `McaCallHandler` checks whether B-party's number is subscribed to MCA:
   - **If B-party IS subscribed to MCA:**
     a. `McaCallHandler` inserts an entry into the `mca_call_detail` table.
     b. It generates a test message and inserts it into `gmat_msg_store`.
     c. The SMS Gateway sends the test message to the SMSC and waits for a delivery status back from the SMSC.
     d. If the status is DELIVERED, the SMS Gateway notifies Unip SMS with status DELIVERED.
     e. Unip SMS deletes the entry from `mca_call_detail` and inserts an entry into `gmat_msg_store` using the message template.
     f. The SMS Gateway sends the final message to the SMSC, which delivers it to the user.
   - **If B-party is NOT subscribed to MCA:**
     a. `McaCallHandler` sends a flag-down request to the HLR.
     b. The HLR flags down that number.
4. HLR request types (Gambia): flag-up request = type 3, flag-down request = type 4.

Note — how this differs from the generic MCA flow in Section 4.2.2: the generic flow's eligibility check happens at Recording War (is the subscriber a Voicemail subscriber?) *before* the call ever reaches the MCA Handler; this Gambia flow's eligibility check happens *inside* `McaCallHandler` itself, and is checked directly against MCA subscription rather than Voicemail subscription. The generic flow also does not describe a flag-down path.

Update (confirmed via Section 5's shared subscription flow): flag-up = type 3 is now confirmed as the shared, generic HLR request-type code used across all three sites' subscription flow (Section 5.5), not Gambia-specific — the enable/flag-up side of this numbering applies platform-wide. Flag-**down** = type 4, and the flag-down path itself (sent when B-party is NOT subscribed to MCA), remain specific to this Gambia MCA flow as documented here — no equivalent flag-down step is described anywhere in the generic MCA flow (Section 4.2.2) or the shared subscription flow (Section 5), so that part is not confirmed as generic-platform (Expresso/Qcell-SL) behavior.

## 5. Subscription Management

Subscribers can subscribe to (or unsubscribe from) Voicemail, Voicenote, and MCA through four supported interfaces: SMS, USSD, Web, and, in some deployments, IVR. Irrespective of the interface used, every subscription request is ultimately funneled into the central Rule Engine, which performs the same three core operations in sequence: HLR flag-up, charging, and subscription persistence, before confirming success back to the subscriber.

### 5.1 Subscription via SMS Interface

> **Site scope: this flow (and the shared Rule Engine → HLR → Charging sequence within it) is COMMON to all three sites — Expresso, Qcell-SL, and Gambia — for whichever of the three services (MCA, Voicemail, Voicenote) a given site actually offers. It is the MECHANISM that is shared, not a claim that every site offers every service. (Contrast with Section 4.2.3, which covers a different topic — the Gambia-only missed-call *event* flow — not the subscription-request flow described here.)**
>
> **Service availability per site: Gambia (Qcell-Gambia) currently offers ONLY the MCA service — Voicemail and Voicenote are NOT available/subscribable on Gambia. Expresso and Qcell-SL offer all three services (MCA, Voicemail, Voicenote). Do not present a Voicemail or Voicenote subscription question as applicable to Gambia.**

To subscribe via SMS, the subscriber sends a keyword-based SMS — for example, SUBSCRIBEMCA or SUBSCRIBEVM — to a designated subscription short code (e.g., 144, used here purely as an illustrative example; the actual short code is operator/deployment-specific and configured per client).

1. The subscription request lands on the SMS Gateway (forwarded there by the network's SMSC).
2. The SMS Gateway forwards the request to Unip SMS (to subscribe the service), after setting/normalizing the required parameters.
3. Unip SMS forwards the request to the Rule Engine.
4. The Rule Engine checks `vcc_subscription_master` to see whether the number is already subscribed to that service.
5. **If ALREADY subscribed:**
   a. The Rule Engine responds to Unip SMS: "user already subscribed".
   b. Unip SMS inserts a message into `gmat_msg_store` using the appropriate template.
   c. The SMS Gateway fetches it from `gmat_msg_store` and sends it to the SMSC.
   d. The SMSC delivers it to the user.
6. **If NOT subscribed:**
   a. The Rule Engine sends a flag-**up** request (type 3) to the HLR — via Telemune HLR, which in turn hits the network-side HLR — to enable the service against the subscriber's profile.
   b. On a successful flag-up response, the Rule Engine hits Telemune Charging, which hits the Charging Gateway to deduct the subscription amount for the requested service.
   c. **If charging FAILS** (insufficient balance): the subscriber is told "low balance" — the subscription does not complete, and the Rule Engine does not insert any new subscription record.
   d. **If charging SUCCEEDS:** the Rule Engine logs the outcome as "Successfully subscribed for Voicemail" (or Voicenote / MCA, as applicable), and inserts subscription records into `vcc_subscription_master`, `vcc_auth_user`, and `vcc_mailbox_log`. It then responds to Unip SMS: "successfully subscribed".
   e. Unip SMS fetches the subscriber's number from these tables along with the appropriate confirmation message template from `lbs_template`, and inserts the composed message into `gmat_msg_store`.
   f. The SMS Gateway fetches the pending message from `gmat_msg_store` and sends it to the SMSC, which delivers it to the user. After successful delivery, the SMS Gateway deletes the corresponding entry from `gmat_msg_store`.

Note: The same end-to-end procedure — including both the already-subscribed and not-subscribed branches above — applies identically for Voicenote and MCA subscriptions via SMS, and identically across Expresso, Qcell-SL, and Gambia, for whichever service the site in question actually offers (Gambia: MCA only — see the service-availability note above); only the service keyword and the resulting confirmation message differ.

### 5.2 Subscription via USSD Interface

To subscribe via USSD, the subscriber dials *123#. This presents a menu with options such as Subscribe, Unsubscribe, and Help, driven by an XML menu definition stored in the SCEDB (Service Creation Environment Database).

1. The USSD request is first received by the USSD Server.
2. The request is passed to the USSD XML Parser, which drives the menu flow based on the XML stored in SCEDB, presenting the Subscribe / Unsubscribe / Help options to the subscriber.
3. When the subscriber selects Subscribe, the XML flow triggers a hit to the USSD API.
4. The USSD API forwards the request to the Rule Engine.
5. The Rule Engine performs the same HLR flag-up and charging sequence described in Section 5.1.
6. On success, the USSD Server sends the response back through the USSD Gateway, and the subscriber receives a pop-up on their handset confirming successful subscription.

### 5.3 Subscription via Web Interface

The platform also provides a Web interface (also referred to as MCA Admin) for client-side/administrative subscription management. The client opens the provided URL, which presents a subscriber form containing fields such as:

- MSISDN (subscriber number)
- Service (Voicemail / Voicenote / Missed Call Alert)
- Plan name (specific to the selected service)

After the user fills in these fields and submits the form, the request is sent to the Rule Engine, which processes it through the same flag-up and charging sequence, and inserts the subscriber's details into the same three tables — vcc_subscription_master, vcc_mailbox_log, and vcc_auth_user. On success, the web interface displays a "Successfully Subscribed" confirmation to the user.

### 5.4 Subscription via IVR Interface

For certain deployments/sites, subscription is additionally supported through an IVR (Interactive Voice Response) flow, handled by the IVR War component. The detailed IVR subscription flow follows the same underlying Rule Engine → HLR → Charging sequence as the other interfaces.

### 5.5 Common Backend Subscription Sequence

> **This entire sequence — including the already-subscribed check, flag-up, charging, and the low-balance/failure path below — is a COMMON mechanism across all three sites (Expresso, Qcell-SL, Gambia), applied to whichever of MCA/VM/VN a given site actually offers. It is not site-specific as a MECHANISM, but service AVAILABILITY differs per site: Gambia offers MCA only (no Voicemail or Voicenote); Expresso and Qcell-SL offer all three.**

Regardless of the originating interface (SMS, USSD, Web, or IVR), every subscription request converges on the same backend sequence orchestrated by the Rule Engine:

1. **Already-subscribed check:** Rule Engine checks vcc_subscription_master. If the number is already subscribed to the requested service, the Rule Engine responds "user already subscribed" and the sequence ends at step 4 (Notification) without repeating flag-up/charging.
2. **Flag-up (type 3):** Rule Engine → Telemune HLR → HLR (service enablement on subscriber profile) — only when not already subscribed.
3. **Charging:** Rule Engine → Telemune Charging → Charging Gateway (fee applied for the service). If charging fails (insufficient balance), the subscriber is told "low balance" and the subscription does NOT complete — no record is written to vcc_subscription_master, vcc_auth_user, or vcc_mailbox_log.
4. **Persistence:** Only on successful charging, subscription details are written into vcc_subscription_master, vcc_auth_user, and vcc_mailbox_log, and the Rule Engine responds "successfully subscribed".
5. **Notification:** A confirmation message (the outcome from step 1 or step 4 above) is composed — using lbs_template for a new subscription — staged in gmat_msg_store, and delivered to the subscriber through the SMS Gateway, USSD pop-up, or Web confirmation screen, depending on the interface used.

## 6. Key Database Tables

The following tables are central to the subscription and messaging workflow described in Section 5:

| Table Name | Purpose |
|---|---|
| vcc_subscription_master | Master table holding the subscriber's active subscription records for VM, VN, and MCA services (service type, plan, status). |
| vcc_auth_user | Holds subscriber authentication/profile data used to validate a subscriber's eligibility for platform services. |
| vcc_mailbox_log | Logs mailbox-related activity for the subscriber (associated with voicemail/voicenote mailbox usage). |
| lbs_template | Stores message templates (e.g., subscription confirmation text) used to compose outbound notifications. |
| gmat_msg_store | Staging table for outbound messages: Unip SMS inserts the composed confirmation/notification message here; the SMS Gateway fetches and sends it, then deletes the entry once delivered. |
| mca_call_detail | Logs missed-call event details captured by the MCA Handler (e.g., caller number, timestamp) for calls that are treated as Missed Call Alert events rather than voicemail recordings. |

## 7. Voicemail (VM) — Functional Description

### 7.1 Overview

The Voice Mail Service (VMS) allows subscribers to receive voice messages when they cannot answer incoming calls. Instead of the caller hearing generic failure announcements such as "switched off" or "not reachable" — or experiencing repeated call failures — the call is redirected to the VCC Platform, where the caller is prompted to leave a voice message for the intended (B-party) subscriber.

Functionally: when A-party calls B-party, and B-party's number is unreachable / not answering, and B-party is a subscriber of the Voicemail service, the platform plays a prompt to A-party — for example: "Welcome to voicemail. The user's phone is out of network. You can record your message after the beep." A-party can then record a voice message for B-party after hearing the beep tone. As described in Section 4.1, a recording of up to 30 seconds is treated as Voicemail; a recording longer than 30 seconds is treated as Voicenote.

### 7.2 Voicemail Recording — Call Flow

The Voicemail recording flow proceeds as follows once the call has been redirected into the VCC platform:

1. The call lands on the VCC platform's TeleSwitch component (redirected from the MSC via SIP INVITE, as described in Section 3).
2. TeleSwitch plays the IVR prompt informing the caller (A-party) that they may record their message after the beep tone.
3. Once the caller records their message, the recorded audio is saved on the TeleSwitch server, inside a dedicated voice folder.
4. The recording event is passed via ESL (Event Socket Layer) to the backend vcc_recording_war application.
5. vcc_recording_war first checks the B-party subscriber's profile to confirm that they are, in fact, subscribed to the Voicemail service.
6. Once eligibility is confirmed, the caller is allowed to proceed with recording their message.
7. vcc_recording_war then persists the recording's metadata to the database — including the file name, date, and recording duration — for later retrieval by the subscriber.

Note: The Voicemail and Voicenote retrieval flow is covered in Section 8. The detailed Voicenote recording flow is planned to be added in a subsequent revision of this document (see Section 9).

### 7.3 Summary Table — Voicemail Recording Data Points

| Data Point | Description |
|---|---|
| File Name | Unique identifier/filename under which the recorded voicemail is stored on the TeleSwitch voice folder / referenced in the database. |
| Date | Timestamp of when the voicemail message was recorded. |
| Recording Duration | Length of the recorded voicemail message, captured by vcc_recording_war and stored in the database. A duration of up to 30 seconds classifies the recording as Voicemail; longer than 30 seconds classifies it as Voicenote (see Section 4.1). |
| Subscription Profile Check | Validation performed by vcc_recording_war to confirm the B-party is an active Voicemail subscriber before allowing/persisting the recording. |

## 8. Voicemail & Voicenote Retrieval — Call Flow

Once a voice message has been recorded (Section 7.2), the subscriber can dial in to retrieve and listen to their stored Voicemail/Voicenote messages. The retrieval flow is common to both services and proceeds as follows:

1. The retrieval call arrives on TeleSwitch via the IVR route.
2. From TeleSwitch, the call is passed to Plivo.
3. From Plivo, the call is passed to the XML Parser.
4. The XML Parser plays the retrieval prompt(s) to the subscriber, driven by an XML menu definition — this XML is stored in the SCEDB database (the same configuration database used for the USSD menu flow described in Section 5.2).
5. Following the prompt, the subscriber listens to their stored recording(s).

Note: This retrieval mechanism is shared by both Voicemail and Voicenote — the subscriber listens to the recording of either service through the same TeleSwitch → Plivo → XML Parser (SCEDB-driven) IVR flow described above.

## 9. Planned Additions to this Document

The following item remains pending for incorporation in a future revision of this documentation:

- **Voicenote — detailed recording flow.** The recording is expected to mirror the Voicemail recording flow in Section 7.2, differing only in that a recording longer than 30 seconds is classified as Voicenote (see Section 4.1). The exact step-by-step flow is yet to be confirmed.

## 10. Glossary of Abbreviations

| Abbreviation | Full Form |
|---|---|
| VCC | Voice Call Completion |
| VM / VMS | Voicemail / Voice Mail Service |
| VN | Voicenote |
| MCA | Missed Call Alert |
| MSC | Mobile Switching Centre |
| SMSC | Short Message Service Centre |
| SMS GW | SMS Gateway |
| USSD | Unstructured Supplementary Service Data |
| HLR | Home Location Register |
| SCEDB | Service Creation Environment Database |
| IVR | Interactive Voice Response |
| ESL | Event Socket Layer / Library |
| SIP | Session Initiation Protocol |
| MSISDN | Mobile Station International Subscriber Directory Number |
