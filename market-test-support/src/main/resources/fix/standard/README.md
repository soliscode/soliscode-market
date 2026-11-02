# The standard FIX 4.4 dictionary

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
