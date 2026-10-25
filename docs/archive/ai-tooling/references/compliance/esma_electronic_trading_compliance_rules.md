# MiFID II / MiFIR Compliance Rules for Electronic Trading Markets

> **Disclaimer:** This document is a reference summary of MiFID II and MiFIR rules as they apply to electronic trading markets, current as of March 2026. It is not legal advice. The MiFID II/MiFIR framework is extensive and continues to evolve — always consult the official ESMA website (esma.europa.eu), the EU Official Journal, and qualified legal counsel for authoritative compliance guidance. Rules may vary by Member State depending on national transposition.

---

## Table of Contents

1. [Legislative Overview & Timeline](#1-legislative-overview--timeline)
2. [Scope & Regulated Entities](#2-scope--regulated-entities)
3. [Trading Venue Categories](#3-trading-venue-categories)
4. [Authorisation & Registration Requirements](#4-authorisation--registration-requirements)
5. [Organisational Requirements](#5-organisational-requirements)
6. [Pre-Trade Transparency](#6-pre-trade-transparency)
7. [Post-Trade Transparency](#7-post-trade-transparency)
8. [Transaction Reporting (Article 26 MiFIR)](#8-transaction-reporting-article-26-mifir)
9. [Best Execution](#9-best-execution)
10. [Algorithmic & High-Frequency Trading](#10-algorithmic--high-frequency-trading)
11. [Systematic Internalisers (SIs)](#11-systematic-internalisers-sis)
12. [Consolidated Tape](#12-consolidated-tape)
13. [Market Microstructure Rules](#13-market-microstructure-rules)
14. [Commodity Derivatives & Position Limits](#14-commodity-derivatives--position-limits)
15. [Trading Obligations](#15-trading-obligations)
16. [Investor Protection & Conduct Rules](#16-investor-protection--conduct-rules)
17. [Market Abuse Regulation (MAR) Interface](#17-market-abuse-regulation-mar-interface)
18. [Recordkeeping & Data Retention](#18-recordkeeping--data-retention)
19. [Third-Country Firms & Equivalence](#19-third-country-firms--equivalence)
20. [MiFID III / MiFIR II Review (2024 Amendments)](#20-mifid-iii--mifir-ii-review-2024-amendments)
21. [UK MiFID (Post-Brexit)](#21-uk-mifid-post-brexit)
22. [Key Regulatory Technical Standards (RTS) Reference](#22-key-regulatory-technical-standards-rts-reference)

---

## 1. Legislative Overview & Timeline

MiFID II and MiFIR together form the cornerstone of EU financial markets law for secondary trading. They replaced the original MiFID I (2007) with a substantially expanded and more detailed regulatory framework.

### Core Legal Texts

| Instrument | Reference | Summary |
|---|---|---|
| **MiFID II** | Directive 2014/65/EU | Markets in Financial Instruments Directive — sets out authorisation, organisational, and conduct standards for investment firms and trading venues; implemented into national law by Member States |
| **MiFIR** | Regulation (EU) No 600/2014 | Markets in Financial Instruments Regulation — directly applicable in all Member States; governs transparency obligations, transaction reporting, trading obligations, and third-country access |
| **MiFID III** (Amending Directive) | Directive (EU) 2024/790 | Amends MiFID II; entered into force 28 March 2024; transposition deadline for Member States: 29 September 2025 |
| **MiFIR II** (Amending Regulation) | Regulation (EU) 2024/791 | Amends MiFIR; entered into force and directly applicable from 28 March 2024 |

### Key Dates

- **3 January 2018:** Original MiFID II / MiFIR application date
- **28 March 2024:** MiFID III / MiFIR II entered into force
- **29 September 2025:** Member State deadline to transpose MiFID III into national law
- **1 May 2025:** Revised RTS 1 (equity transparency) began applying
- **2 March 2026:** Majority of revised transparency requirements (RTS 1/RTS 2 amendments) apply
- **1 April 2026:** Planned go-live of amended transaction reporting and ESMA register

### Regulatory Architecture

MiFID II / MiFIR operates on three levels:

- **Level 1:** Directive and Regulation texts (MiFID II and MiFIR)
- **Level 2:** Delegated Regulations and Delegated Directives, Regulatory Technical Standards (RTS) and Implementing Technical Standards (ITS) — developed by ESMA and adopted by the European Commission
- **Level 3:** ESMA guidelines, Q&As, and opinions for consistent application across Member States

---

## 2. Scope & Regulated Entities

### Subject Matter Scope
MiFID II / MiFIR applies to investment services and activities carried out in relation to **financial instruments**, including:
- Transferable securities (equities, bonds, other securitised instruments)
- Money market instruments
- Units in collective investment undertakings
- Derivatives (interest rate, FX, equity, credit, commodity, emissions)
- Emission allowances

### Entities in Scope
- **Investment firms** authorised in the EU providing investment services or performing investment activities
- **Credit institutions** when providing investment services
- **Market operators** operating regulated markets, MTFs, or OTFs
- **Third-country firms** accessing EU clients (subject to equivalence or branch requirements)
- **Systematic Internalisers (SIs)**

### Entities Out of Scope (Key Exemptions)
- Persons dealing on own account in commodity derivatives, emission allowances, or related derivatives — provided they do not provide other investment services and are not part of a group carrying on banking activity
- Operators of transmission system networks under certain conditions
- Collective investment undertakings and pension funds when managed by a regulated entity
- Central banks and public bodies managing national debt

---

## 3. Trading Venue Categories

MiFID II establishes four categories of venue or entity through which financial instruments can be traded:

### Regulated Market (RM)
A multilateral system operated by a market operator that brings together multiple third-party buying and selling interests in financial instruments in a way that results in a contract. RMs are subject to the strictest organisational and transparency requirements.

- Require authorisation by the National Competent Authority (NCA) of the home Member State
- Must operate transparent and non-discriminatory rules
- Cannot execute client orders against proprietary capital or engage in matched principal trading
- Must have robust systems for market surveillance, circuit breakers, and tick size compliance

### Multilateral Trading Facility (MTF)
A multilateral system operated by an investment firm or market operator that brings together multiple third-party buying and selling interests in financial instruments in a way that results in a contract.

- Operated by an authorised investment firm or market operator
- Subject to similar transparency requirements as RMs
- Cannot execute client orders against proprietary capital or engage in matched principal trading
- Common vehicle for electronic trading platforms in equities and bonds

### Organised Trading Facility (OTF)
Introduced by MiFID II. A multilateral system for non-equity instruments only (bonds, structured finance products, emission allowances, derivatives) where multiple third-party buying and selling interests interact in a way that results in a contract.

- **Key distinction from RM/MTF:** Execution is on a **discretionary basis** — the OTF operator may exercise judgment in how orders are executed or matched
- OTF operators may deal on own account only in illiquid sovereign debt instruments
- A single legal entity cannot simultaneously operate an OTF and be an SI
- Subject to the same pre- and post-trade transparency obligations as RMs and MTFs for the relevant instruments

### Systematic Internaliser (SI)
An investment firm that deals on own account by executing client orders outside a trading venue on an organised, frequent, systematic, and substantial basis.

- Not a multilateral system — bilateral trading only
- Subject to quote publication requirements (pre-trade transparency)
- Full post-trade transparency obligations apply
- A single legal entity cannot be an MTF/OTF and an SI simultaneously

---

## 4. Authorisation & Registration Requirements

### Investment Firm Authorisation
Investment firms must be authorised by their home Member State NCA under Title II of MiFID II. Authorisation requirements include:

- Fit and proper management body members
- Adequate initial capital (based on the investment services provided)
- Robust governance arrangements including independent risk management, compliance, and internal audit functions
- Adequate organisational structure and internal control frameworks
- Professional indemnity insurance where relevant (for certain smaller firms under IFD/IFR)

### Passporting
Once authorised in one EU Member State, an investment firm can provide services across all EU Member States via the **MiFID II passport**, either by:
- Cross-border provision of services (notification to home NCA)
- Establishing a branch in the host Member State

### Trading Venue Authorisation
- RMs require formal authorisation as a regulated market from the home NCA
- MTFs and OTFs require authorisation as investment services/activities within the firm's existing authorisation
- All trading venues must notify their home NCA and ESMA of relevant operational details

### Approved Publication Arrangements (APAs)
Entities providing post-trade transparency publication services must be authorised as APAs by their home NCA. Following the MiFIR II review, technical standards for APA authorisation were published in November 2025.

### Approved Reporting Mechanisms (ARMs)
Entities reporting transactions to NCAs on behalf of investment firms must be authorised as ARMs.

### Designated Publishing Entities (DPEs)
Introduced by MiFIR II. NCAs may grant DPE status to investment firms that are party to OTC transactions, making them responsible for publishing those transactions through an APA.

---

## 5. Organisational Requirements

### General Requirements for Investment Firms (Title II MiFID II)
All investment firms must:
- Establish and maintain effective organisational and administrative arrangements to prevent conflicts of interest
- Maintain adequate financial resources
- Use systems and procedures to safeguard client assets
- Ensure continuity and regularity of investment services
- Take reasonable steps to avoid undue operational risk

### Governance & Management Body
- The management body must collectively have adequate knowledge, skills, and experience
- Members must be of sufficient good repute and integrity
- Time commitment limits apply (maximum number of directorships)
- Management body must define, oversee, and be accountable for the implementation of governance arrangements
- Diversity policies encouraged

### Compliance Function
- Investment firms must maintain a **permanent, effective, and independent compliance function**
- The compliance officer must have authority, resources, and access to relevant information
- Compliance must monitor and assess adequacy of firm's measures and procedures
- Annual compliance report to senior management

### Risk Management
- Firms must maintain an **independent risk management function**
- Must implement policies and procedures to identify, measure, manage, and monitor all material risks
- Risk tolerance limits must be set and reviewed regularly

### Internal Audit
- Where proportionate, firms must maintain an internal audit function to carry out audit plans and review compliance with firm's policies

### Conflicts of Interest
- Firms must take all appropriate steps to identify, prevent, and manage conflicts of interest between the firm and its clients, or between clients
- Conflicts of interest policy must be documented and disclosed to clients where unavoidable
- Particular focus on: research and order execution; order allocation; personal account dealing; receipt of inducements

---

## 6. Pre-Trade Transparency

Pre-trade transparency requires trading venues and, in certain cases, SIs to publish current bid and offer prices and the depth of trading interests before trades are executed.

### Equity Instruments (Shares, ETFs, Depositary Receipts, Certificates)

**Trading venues** must make public current bid/offer prices and the depth of interests at those prices on a continuous basis during trading hours.

**Waivers** are available — NCAs may grant waivers for:
- **Reference price waiver:** Orders that reference a price generated by another system (e.g., mid-price crossing)
- **Negotiated transaction waiver:** Negotiated transactions subject to conditions other than the current market price
- **Large in scale (LIS) waiver:** Orders that are large in scale compared with normal market size
- **Order management facility waiver:** Orders held in an order management facility pending disclosure

**Volume Cap Mechanism (VCM):** Dark trading using reference price and negotiated transaction waivers is subject to a volume cap — trading in any single share using these waivers cannot exceed **7.5% of overall EU trading** over a rolling 12-month period. A **single venue cap of 3.75%** also applies.

### Non-Equity Instruments (Bonds, Structured Finance, Derivatives, Emission Allowances)

Pre-trade transparency for non-equity instruments was a major innovation of MiFID II. Trading venues must publish:
- Current bid/offer prices
- Depth of trading interests

**Waivers** for non-equity instruments include:
- Orders that are large in scale (LIS)
- Orders above the size specific to the instrument (SSTI threshold)
- Instruments for which there is no liquid market (where an NCA has granted a waiver)
- Request-for-quote (RFQ) systems: on request, rather than continuous publication

### Tick Size Regime
Trading venues must adopt **minimum tick sizes** for shares and depositary receipts as prescribed by the tick size tables in Commission Delegated Regulation (EU) 2017/588 (RTS 11). Tick sizes are based on the price and average daily number of transactions of the instrument.

---

## 7. Post-Trade Transparency

Post-trade transparency requires publication of the price, volume, and time of transactions as close to real-time as possible after execution.

### Equity Instruments
- Trading venues must make trade data public as close to real-time as possible (within **one minute** of the transaction)
- **Deferred publication** may be permitted for large-in-scale trades; details depend on NCA decisions

### Non-Equity Instruments
Post-trade transparency for non-equity instruments applies to trades on trading venues and OTC trades in instruments "Traded on a Trading Venue" (TOTV).

**Deferral regimes for non-equity instruments:** NCAs may permit deferred publication based on instrument liquidity and trade size, choosing from seven possible regimes including:
- End-of-day publication
- Deferred publication the following day (T+1)
- Extended deferral of up to 4 weeks (for illiquid instruments or very large trades)
- Publication of aggregated data without identifying the specific instrument

### Publication Infrastructure
- **Trading venues** publish pre- and post-trade data for on-venue trades
- **APAs (Approved Publication Arrangements)** publish post-trade data for OTC trades (and DPE-reported trades under MiFIR II)
- **Reasonable commercial basis:** Trading venues and APAs must make pre- and post-trade data available on a reasonable commercial basis and free of charge 15 minutes after publication

### Revised Transparency Requirements (from 2 March 2026)
The amended RTS 1 (equity) and RTS 2 (non-equity), published in the EU Official Journal on 23 November 2025, introduced updated calibrations of liquidity thresholds and deferral regimes. Most provisions apply from 2 March 2026.

---

## 8. Transaction Reporting (Article 26 MiFIR)

### Obligation
Investment firms must report **complete and accurate details of transactions** in financial instruments to their NCA as quickly as possible and no later than the **close of the following working day (T+1)**.

### Scope
Reporting is required for transactions in:
- Financial instruments admitted to trading or traded on a trading venue
- Financial instruments where the underlying is a financial instrument admitted to trading or traded on a trading venue
- Financial instruments where the underlying is an index or basket composed of financial instruments traded on a trading venue

### Reporting Fields
Transaction reports must include approximately 65 data fields including:
- Instrument identifier (ISIN)
- Transaction date and time (to microsecond precision for certain venues)
- Price, quantity, currency
- Buyer and seller identification (using **Legal Entity Identifier — LEI** for legal entities; **National Client Identifier** for individuals)
- Trader and decision-maker identifiers
- Flags: algorithmic trading flag, short sale flag, waiver flags
- Venue of execution

### Reporting Mechanisms
Firms may report via:
1. **Directly to the NCA**
2. **Via an Approved Reporting Mechanism (ARM)** on their behalf
3. **Via the trading venue** for on-venue trades (the venue reports on behalf of the firm)

### Legal Entity Identifier (LEI)
All legal entity counterparties must have an LEI to be included in transaction reports. The MiFID II requirement has significantly driven global LEI adoption.

### Forthcoming Changes (RTS 22 Revision)
ESMA submitted the revised RTS 22 to the European Commission in Q2 2025. Application is expected approximately 12 months from publication. Changes include alignment with EMIR and SFTR reporting, new fields, and revised validation rules. The amended reporting infrastructure is scheduled to go live in April 2026.

---

## 9. Best Execution

### Investment Firm Obligation
Investment firms must take **all sufficient steps** to obtain the best possible result for their clients when executing orders, taking into account:
- **Price**
- **Costs** (explicit and implicit)
- **Speed** of execution
- **Likelihood of execution and settlement**
- **Size and nature** of the order
- **Any other relevant consideration**

For retail clients, the best possible result is typically determined primarily by **total consideration** (price plus costs).

### Order Execution Policy
Investment firms must:
- Establish and implement an **order execution policy**
- List the trading venues on which the firm places significant reliance
- Publish the policy and obtain prior consent from clients
- **Monitor** the effectiveness of the policy and correct any deficiencies
- **Review annually** and whenever a material change occurs

### Best Execution Reporting
Under MiFIR (Article 27), trading venues and execution venues must publish **execution quality data** annually (RTS 27). Investment firms must publish the **top five execution venues** used for each class of financial instruments (RTS 28).

> **Note:** Following the MiFID II Quick Fix (2021), the requirement to publish RTS 27 and RTS 28 reports was suspended for a period. Requirements have been revised under MiFID III / MiFIR II with updated calibration.

### Client Order Handling
Investment firms must:
- Promptly and fairly execute comparable client orders sequentially
- Not misuse information relating to pending client orders
- Avoid holding client orders back when they could be executed
- For aggregated orders, allocate on a fair and consistent basis

---

## 10. Algorithmic & High-Frequency Trading

### Definitions

**Algorithmic trading:** Use of computer algorithms to automatically determine parameters of orders (whether to initiate, timing, price, quantity, how to manage the order) with limited or no human intervention. Does not include systems used solely for order routing or confirmation.

**High-Frequency Algorithmic Trading (HFAT):** A subset of algorithmic trading characterised by:
- Infrastructure intended to minimise latencies
- System-determined order initiation, generation, routing, or execution without human intervention for individual trades
- High message intraday rates (orders, quotes, cancellations)

### Requirements for Investment Firms Engaging in Algorithmic Trading

**Authorisation**
Firms using HFT techniques must be authorised under MiFID II unless they fall within a specific exemption (exemptions for proprietary traders and group entities were narrowed under MiFID II).

**Systems & Controls**
Firms must have:
- Effective systems and risk controls to ensure trading systems are **resilient and have sufficient capacity**
- Appropriate **trading thresholds and limits**
- Mechanisms to prevent **incorrect orders** being sent
- Systems that **cannot be used for market abuse**
- **Pre-trade controls** including order price collars, volume limits, maximum order values, and position limits
- **Kill switches** to cancel all or part of outstanding orders immediately
- **Real-time monitoring** of trading activity
- **Business continuity arrangements**

**Testing**
Algorithms must be tested before deployment, including through **conformance testing** with trading venues. Testing must verify that algorithms work as intended under various market conditions.

**Annual Self-Assessment**
Firms must conduct an annual self-assessment of their algorithmic trading and submit a report to their NCA.

**Recordkeeping**
Firms must maintain **time-sequenced records** of algorithmic trading systems and trading algorithms for at least **five years**, including:
- Details of the person responsible for each algorithm
- Nature of each decision or execution algorithm
- Key compliance and risk controls
- All orders generated and cancelled

**Algo ID & Short Code Reporting**
In transaction reports and audit trails, firms must identify the algorithm responsible for each trading decision using an **Algorithm ID** and the relevant **short codes** for trader/client identification.

### Market Making Strategies
Firms engaging in algorithmic trading that pursue **market making strategies** on a trading venue must:
- Enter into a **written market making agreement** with the venue
- Carry on market making activity **continuously** during a specified proportion of the venue's trading hours (except under exceptional circumstances — e.g., extreme volatility)
- Have effective systems and controls to ensure compliance

### Requirements for Trading Venues
Trading venues on which algorithmic trading occurs must:
- Have systems, procedures, and arrangements to ensure their systems are resilient and have adequate capacity
- Implement **circuit breakers** to temporarily halt or constrain trading if there is a significant price movement
- Ensure members and participants have appropriate testing facilities
- Require members to carry out testing of algorithms used to trade on the venue
- Monitor for compliance with rules and for signs of market abuse
- **Co-location:** If offering co-location services, must do so on a transparent, fair, and non-discriminatory basis

---

## 11. Systematic Internalisers (SIs)

### Definition
An SI is an investment firm that deals on own account when executing client orders **outside a trading venue** on an **organised, frequent, systematic, and substantial basis**.

Under MiFIR II, the quantitative test for assessing "frequent, systematic, and substantial" has been modified. The qualitative test (organised and systematic) has been retained.

### SI Quote Publication Requirements

**Equity and equity-like instruments:**
- SIs must publish firm quotes in liquid instruments on a regular and continuous basis during normal trading hours
- Quotes must be for a **standard market size** or up to the size of a client order
- Quotes must be at competitive prices

**Non-equity instruments (bonds, derivatives, SFPs, emission allowances):**
- SIs must publish firm quotes when they agree to do so and upon request
- For liquid instruments: quotes must be published continuously or on request
- For illiquid instruments: quotes may be provided on request

### Execution Obligations
- SIs may update or withdraw quotes in exceptional market conditions
- SIs must execute at the published quote for orders up to standard market size from retail clients
- For professional clients: SIs may negotiate prices subject to conditions

### Post-Trade Transparency
SIs have full post-trade publication obligations for all OTC trades in TOTV instruments, typically via an APA.

---

## 12. Consolidated Tape

### Background
A major gap under the original MiFID II was the absence of a single consolidated source of trading data. Execution data was fragmented across multiple APAs and trading venues with no common format.

### MiFIR II: Consolidated Tape Providers (CTPs)
MiFIR II introduces mandatory **Consolidated Tape Providers (CTPs)** for different asset classes:

- **Bonds CTP:** Will consolidate post-trade data for bonds — first to be introduced
- **Equities CTP:** Will consolidate pre- and post-trade data for equities and ETFs
- **Derivatives CTP:** To follow

### Key Features
- ESMA will run a competitive selection procedure to appoint a single CTP per asset class
- CTPs will distribute standardised, consolidated data feeds
- Trading venues, APAs, and SIs will be required to contribute data to the CTP
- Revenue sharing mechanism: the CTP will redistribute revenue to data contributors
- **Technical standards** for CTP authorisation and organisational requirements were published in the EU Official Journal on 3 November 2025

---

## 13. Market Microstructure Rules

### Tick Size Regime
Commission Delegated Regulation (EU) 2017/588 (RTS 11) establishes minimum tick sizes for shares and depositary receipts traded on EU trading venues, based on:
- The **liquidity band** of the instrument (determined by average daily number of transactions)
- The **price** of the instrument

Tick sizes are uniform across all trading venues for the same instrument, preventing a "race to the bottom" on tick size.

### Circuit Breakers & Volatility Safeguards
Trading venues must implement:
- **Halt mechanisms** that can temporarily suspend or constrain trading when a significant price movement occurs within a short period
- The parameters for halts must be calibrated to the liquidity of the individual instrument
- Halts must be reported to the NCA immediately

### Fee Structures
Trading venue fee structures must be:
- **Transparent, fair, and non-discriminatory**
- Not create incentives for disorderly trading or market abuse
- Not provide rebates that could incentivise behaviour contrary to the orderly market objectives

### Non-Discriminatory Access
- Trading venues must have transparent, non-discriminatory, and objective membership/participant criteria
- Participants that meet the criteria must be permitted access
- Trading venues must not unreasonably restrict access to clearing services

### Clock Synchronisation
Investment firms and trading venues must synchronise business clocks to **Coordinated Universal Time (UTC)** with specified precision levels (RTS 25):
- Trading venues with gateways: **100 microseconds** divergence limit
- High-frequency traders: **1 microsecond** divergence limit
- Other investment firms executing transactions: **1 millisecond** divergence limit
- Voice trading venues: **1 second** divergence limit

---

## 14. Commodity Derivatives & Position Limits

### Position Limit Regime
MiFID II establishes a **position limit regime** for commodity derivatives and economically equivalent OTC contracts to prevent market abuse and support orderly pricing and settlement.

**Scope:**
- Agricultural commodity derivatives traded on trading venues (all)
- Critical or significant commodity derivatives (net open interest >300,000 lots over one year)
- Economically equivalent OTC (EEOTC) contracts

**Setting of Limits:**
- NCAs set position limits in consultation with ESMA
- ESMA publishes the list of critical/significant contracts and a database of position limits
- Methodology governed by Commission Delegated Regulation (RTS 21a)

**Spot Month vs Other Months:**
- Separate limits apply for spot month positions and other months

**Exemptions:**
- Non-financial entities hedging commercial risks may apply for exemption from position limits

### Position Management Controls
Trading venues trading commodity derivatives must implement position management controls including powers to:
- Monitor positions
- Obtain information about the purpose and size of a position
- Require a person to reduce a position
- Require a person to return a position to a specified level
- Limit the ability to enter into a commodity derivative

### Position Reporting
Investment firms and market members that hold positions in commodity derivatives and emission allowances must submit **weekly reports** to the NCA and the trading venue, broken down by category (financial institution, investment firm, commercial undertaking, etc.).

---

## 15. Trading Obligations

### Share Trading Obligation (STO)
Under MiFIR (Article 23), investment firms must execute transactions in **shares admitted to trading on an EU regulated market** on:
- A regulated market
- An MTF
- A systematic internaliser
- An equivalent third-country trading venue

OTC trading in EU-listed shares is only permitted where:
- The trade is non-systematic, ad hoc, irregular, and infrequent, or
- The trade is carried out with eligible and professional counterparties and does not contribute to price discovery

### Derivatives Trading Obligation (DTO)
Under MiFIR (Article 28), certain **standardised OTC derivatives** must be traded on:
- A regulated market
- An MTF
- An OTF
- A third-country equivalent venue

ESMA determines which classes of derivatives are subject to the DTO, based on criteria including liquidity and whether they are subject to the EMIR clearing obligation. The DTO applies to the most standardised and liquid interest rate swaps and credit default swaps.

---

## 16. Investor Protection & Conduct Rules

### Client Classification
Investment firms must classify clients into one of three categories:
- **Retail clients** — highest level of protection
- **Professional clients** — presumed to have expertise (institutional investors, large firms, etc.); some protections may be waived
- **Eligible counterparties** — lowest level of protection; generally applies to financial institutions dealing with each other

### Appropriateness & Suitability

**Suitability (for investment advice and portfolio management):**
Firms must obtain information about the client's knowledge, experience, financial situation, investment objectives, and risk tolerance, and ensure recommendations or decisions are **suitable** for the client.

**Appropriateness (for non-advised services):**
For non-complex products through execution-only services, firms must assess whether the client has the necessary **knowledge and experience** to understand the risks. For complex products, a full appropriateness assessment is required.

### Payment for Order Flow (PFOF) — EU Ban
**MiFIR II bans PFOF** across the EU for investment firms. Investment firms may not receive fees, commissions, or monetary or non-monetary benefits from third parties for routing client orders to particular execution venues. Member States had a temporary exemption option that expired; from 29 September 2026 at the latest, the ban applies EU-wide.

> **Note:** The UK FCA retains its own approach to PFOF under post-Brexit rules.

### Inducements & Research
- Investment firms must not accept inducements (commissions or non-monetary benefits from third parties) that conflict with the duty to act in the client's best interest
- **Bundling of research and execution costs** (via soft commissions) was restricted under MiFID II's research unbundling rules
- MiFID III/MiFIR II made adjustments to the research payment framework, including enabling bundling for small/mid-cap research under certain conditions

### Product Governance
- Investment firms manufacturing or distributing financial instruments must have **product governance arrangements**
- Manufacturers must identify a **target market** for each product
- Distributors must ensure products are distributed within the target market
- Regular review of products and their target market performance is required

### Client Reporting
Firms must provide clients with:
- **Annual statements** of the value and performance of portfolios
- **Cost and charges disclosures** (ex-ante and ex-post, including all costs in percentage and monetary terms)
- **Best execution reports**
- **Periodic reporting** on portfolio management activity

---

## 17. Market Abuse Regulation (MAR) Interface

MiFID II operates alongside the **Market Abuse Regulation (MAR, Regulation (EU) 596/2014)**, which prohibits market manipulation and insider trading across EU financial markets. Key interaction points:

### Suspicious Transaction and Order Reports (STORs)
- Trading venues and investment firms have a mandatory obligation to report **suspicious transactions or orders** to the NCA (known as STORs)
- Algorithmic trading must include systems to detect and report suspicious patterns
- Surveillance systems must cover **both orders and transactions**

### Market Manipulation Prohibition
MAR prohibits:
- Conducting transactions or entering orders that give false signals about supply, demand, or price
- Spoofing, layering, and similar order book manipulation
- Disseminating false or misleading information
- Price fixing
- Benchmark manipulation

### Insider Trading
Trading on material, non-public information (inside information) is prohibited. Investment firms must maintain **insider lists** and have procedures to manage information barriers.

### Algorithmic Trading Controls
MiFID II requires that algorithmic trading systems **cannot be used for market abuse purposes**, requiring firms to implement surveillance within their algorithmic systems.

---

## 18. Recordkeeping & Data Retention

### General Retention Period
Records must be retained for a minimum of **five years** (certain records require longer retention).

### Records Required

**Investment firms must record and retain:**
- All orders received, transmitted, executed, or modified
- The identity of the person who initiated and executed each order
- Telephone conversations and electronic communications relating to:
  - Client orders received
  - Transactions on own account
  - Client advice
- All financial instruments and client account records
- Relevant agreements with clients

**Algorithmic trading firms additionally:**
- Time-sequenced records of all orders, quotes, and transactions generated by algorithms
- Records of the algorithm responsible for each order (Algo ID)
- System and algorithm documentation retained for at least **five years**

### Clock Synchronisation Records
Firms must maintain records showing their business clocks are synchronised to UTC within the applicable precision levels.

### Access by Regulators
Records must be:
- Available to NCAs upon request
- Stored in a manner that enables retrieval in a readable format
- Stored in a durable medium (cannot be altered or deleted without authorisation)

---

## 19. Third-Country Firms & Equivalence

### Access for Third-Country Firms
Third-country firms (firms incorporated outside the EU) wishing to provide investment services to EU clients must comply with one of two regimes:

**Equivalence Regime (Wholesale only — Article 46–49 MiFIR):**
- The European Commission must have adopted an equivalence decision for the third country's regulatory framework
- The third-country firm must register with ESMA
- Services limited to **eligible counterparties and per se professional clients** only
- ESMA may impose conditions and monitoring requirements

**Branch Regime (Retail and Professional clients):**
- Third-country firms must establish a **branch** authorised by the NCA of the Member State where the branch is located
- Branch subject to MiFID II organisational and conduct requirements
- No EU-wide passport available for third-country branches — separate authorisation required per Member State

### Third-Country Trading Venues
ESMA assesses third-country trading venues to determine whether trades executed on them count toward EU transparency obligations (for TOTV purposes) and position limit calculations.

### UK Post-Brexit
Following Brexit, the UK is treated as a third country. As of March 2026, the European Commission has not adopted a broad equivalence decision for UK investment firms providing services to EU professional clients, and UK firms require either a branch authorisation per Member State or must rely on reverse solicitation.

---

## 20. MiFID III / MiFIR II Review (2024 Amendments)

### Background
The 2024 review (MiFID III / MiFIR II), which entered into force on 28 March 2024, made significant changes to the MiFID II / MiFIR framework. Key changes include:

### Transparency
- Enhanced pre- and post-trade transparency for **non-equity instruments**, particularly bonds and derivatives
- Revised deferral regimes for non-equity post-trade transparency
- New delegated regulations amending RTS 1 (equity) and RTS 2 (non-equity) published November 2025, applying from March 2026

### Consolidated Tape
- Mandatory consolidated tape introduced for the first time, with CTPs to be appointed by ESMA through competitive selection
- Revenue sharing to incentivise data contribution
- Technical standards published November 2025

### Payment for Order Flow
- EU-wide **ban on PFOF** introduced (with temporary national exemptions), moving toward full harmonisation

### Systematic Internalisers
- Revised SI definition removing the quantitative threshold; assessment now primarily qualitative
- Under UK MiFID, the FCA proposed removal of the SI regime for bonds and derivatives (CP25/20, July 2025)

### Designated Publishing Entity (DPE)
- New DPE regime allows NCAs to grant investment firms responsibility for publishing OTC post-trade data
- ESMA DPE register operational from early 2025

### Research
- Adjustments to research unbundling rules including new provisions for small/mid-cap company research

### Commodity Derivatives
- Changes to position management controls for emission allowance derivatives

---

## 21. UK MiFID (Post-Brexit)

Following Brexit, MiFID II was "onshored" into UK law, primarily through the **Financial Services and Markets Act 2000 (FSMA)** (as amended by the European Union (Withdrawal) Act 2018) and the **FCA Handbook**. The UK now operates its own regulatory framework that mirrors many MiFID II principles but is diverging increasingly.

### Key UK Developments (2024–2025)
- **Wholesale Markets Review:** The FCA conducted a comprehensive review, resulting in changes to equity secondary markets, transparency rules, and market data
- **Bond and Derivatives Transparency:** New rules for trading venues effective **December 2025** (PS 24/14)
- **SI Regime:** The FCA is consulting (CP25/20, July 2025) on removing the SI regime for bonds, derivatives, and related instruments, and on equity market structure reform
- **Research:** UK maintained its own approach to research payments, diverging from EU unbundling rules
- **PFOF:** The FCA has not adopted the EU's outright ban approach; its position is under ongoing review

The **FCA** is the primary regulatory body for UK financial markets, replacing the dual NCA / ESMA structure for UK-specific matters.

---

## 22. Key Regulatory Technical Standards (RTS) Reference

| RTS / ITS | Subject |
|---|---|
| **RTS 1** | Transparency requirements for equity instruments on trading venues |
| **RTS 2** | Transparency requirements for non-equity instruments on trading venues |
| **RTS 3** | Volume cap mechanism for equity dark trading |
| **RTS 6** | Organisational requirements for investment firms engaging in algorithmic trading |
| **RTS 7** | Organisational requirements for trading venues engaged in algorithmic trading |
| **RTS 7a** | Specific requirements for trading venues — amended under MiFIR II review |
| **RTS 8** | Market making agreements and schemes |
| **RTS 9** | Calibration of circuit breakers and publication requirements |
| **RTS 10** | Non-discriminatory access to CCPs and trading venues |
| **RTS 11** | Tick size regime for shares and depositary receipts |
| **RTS 12** | Determination of most relevant market in terms of liquidity |
| **RTS 13** | Authorisation requirements for data reporting services providers |
| **RTS 14** | Determination of qualifying liquid market for non-equity instruments |
| **RTS 15** | Transparency obligations of SIs in equity instruments |
| **RTS 16** | Access to benchmarks for trading venues and SIs |
| **RTS 17** | Transparency obligations of SIs in non-equity instruments |
| **RTS 20** | Criteria for establishing when an activity is ancillary to the main business |
| **RTS 21** | Methodology for calculation of position limits in commodity derivatives |
| **RTS 22** | Transaction reporting obligations (Article 26 MiFIR) — under revision, Q2 2025 submission |
| **RTS 23** | Financial instruments reference data reporting |
| **RTS 24** | Maintenance of order book records |
| **RTS 25** | Clock synchronisation |
| **RTS 26** | Requirements for market makers and their schemes |
| **RTS 27** | Execution quality data publication by execution venues (amended under MiFIR II) |
| **RTS 28** | Annual best execution report by investment firms (amended under MiFIR II) |
| **ITS 4** | Position reporting by trading venues — amended under MiFID III |

---

## Key Terms Glossary

| Term | Definition |
|---|---|
| **APA** | Approved Publication Arrangement — authorised entity for post-trade publication |
| **ARM** | Approved Reporting Mechanism — authorised entity for transaction reporting |
| **CTP** | Consolidated Tape Provider — entity appointed to consolidate market data |
| **DPE** | Designated Publishing Entity — investment firm responsible for OTC post-trade reporting |
| **DTO** | Derivatives Trading Obligation — requirement to trade certain OTC derivatives on regulated venues |
| **ESMA** | European Securities and Markets Authority — EU-level supervisory authority |
| **HFAT** | High-Frequency Algorithmic Trading |
| **ITS** | Implementing Technical Standard |
| **LEI** | Legal Entity Identifier — ISO 17442 global identifier for legal entities |
| **LIS** | Large in Scale — threshold above which transparency waivers or deferrals may apply |
| **MTF** | Multilateral Trading Facility |
| **NCA** | National Competent Authority — domestic financial regulator in each EU Member State |
| **OTF** | Organised Trading Facility |
| **PFOF** | Payment for Order Flow |
| **RM** | Regulated Market |
| **RTS** | Regulatory Technical Standard |
| **SI** | Systematic Internaliser |
| **SSTI** | Size Specific to the Instrument — threshold below which SIs must provide firm quotes |
| **STO** | Share Trading Obligation |
| **STOR** | Suspicious Transaction and Order Report |
| **TOTV** | Traded on a Trading Venue — determines scope of transparency and reporting obligations |
| **VCM** | Volume Cap Mechanism — limits dark trading in equities |

---

*Sources: ESMA (esma.europa.eu), Official Journal of the EU, Norton Rose Fulbright MiFIR Review briefing notes, A&L Goodbody MiFIR transition guidance, AFME MiFID Implementation Guide, AIMA MiFID II/MiFIR resource page.*

*Last updated: March 2026*
