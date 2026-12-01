# The standard FIX dictionaries

## FIX 4.4

`FIX44.xml` is QuickFIX/J's FIX 4.4 data dictionary, unchanged: `FIX44.xml` from
`org.quickfixj:quickfixj-core:2.3.2` (QuickFIX Software License), SHA-256
`241287bc49b0f5ab4765148fa282d7ebe3fd52fc7bc6d8196be3b967fcbdb7b6`. The simulator's connector
uses the same file.

It is here so that tests can speak FIX 4.4 as a client with the standard dictionary would
(T-0351). The venue's own dictionary, `market-session/src/main/resources/artio/FIX44.xml`, extends
it; the venue's messages must still be readable with this one.

- `StandardFix44` checks a captured message against it.
- The Artio codecs generated from it (`com.soliscode.market.test.fix.standard.artiogen`) encode
  messages as such a client would.

Do not edit it: a test that needs a field outside FIX 4.4 belongs with the venue's dictionary.

## FIX 5.0 SP2

`FIX50SP2.xml` is QuickFIX's FIX 5.0 SP2 data dictionary, unchanged (QuickFIX Software License),
SHA-256 `7d34e565586dd4096a08691d10e415b5a2fd531a8dadfcfc831daea419d3c3f3`. It was downloaded on
2026-11-29 from
<https://raw.githubusercontent.com/quickfix/quickfix/master/spec/FIX50SP2.xml>. That is a branch,
which can change, so the hash says which file this is.

It is the independent reference for the FIX 5.0 SP2 order-entry dialect (T-0182, Feature 040 §6.2).
It has no header or trailer: those are FIXT.1.1's. A name the venue's FIX 4.4 dictionary also has is
no proof that its tag means the same in SP2, so the tests compare names as well as numbers.

Do not edit it. The tests check the hash.
