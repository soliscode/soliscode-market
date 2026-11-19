# The standard FIXP/SBE client's schemas

`FixpTestClient` (`com.soliscode.market.test.fixp`) is built from these copies, not from the venue's
codec classes, so that a codec error on the venue side cannot hide behind the same error on the
client's (Feature 042 TST-1, design §10; T-0434). The build generates the client's codecs from them
(`market-test-support/pom.xml`, executions `sbe-generate-client-fixp-session` and
`sbe-generate-client-oe-application`) into packages of its own,
`com.soliscode.market.test.fixp.sbe.session.generated` and
`com.soliscode.market.test.fixp.sbe.oe.generated`. They are build inputs, kept out of the jar's
resources so that they do not shadow the venue's files of the same names on a classpath.

- `fixp-session.xml`: the FIX Trading Community's FIXP 1.1 SBE session schema, byte-identical to
  `v1-1/resources/SBEschemaForFIXP.xml` of <https://github.com/FIXTradingCommunity/fixp-specification>
  at commit `d0b241b438ab61189da92db3056ca56146f1c25e` (SHA-256
  `e14417224cbd625ca21fab118ef8ac1776a0ad7c70799950e1d3e807f4dcdac1`, checked by
  `FixpClientSchemasTest`). Copyright FIX Protocol Ltd. (FIX Trading Community), licensed under the
  Creative Commons Attribution-NoDerivatives 4.0 International Public License
  (<https://creativecommons.org/licenses/by-nd/4.0/>); this notice is its attribution, as
  `market-session/src/main/resources/sbe/fixp-session.NOTICE.md` is the venue's. Whether classes
  generated from it may be distributed is T-0444; this module is test support, never distributed.
- `oe-sbe-v1.xml`: the venue's published SBE order-entry application schema (id 300, version 1),
  as a member would take it from the venue (api-contracts, "Binary Order Entry over FIXP"). A change
  to the venue's schema is not picked up here: the client then speaks the published version, and
  the system tests show whether the venue still takes it.
