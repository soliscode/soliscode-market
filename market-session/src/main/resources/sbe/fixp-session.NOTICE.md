# fixp-session.xml

`fixp-session.xml` is the FIX Trading Community's FIXP 1.1 SBE session schema, copied unchanged
(byte-identical) from the FIXP specification's repository:

- Source: <https://github.com/FIXTradingCommunity/fixp-specification>, file
  `v1-1/resources/SBEschemaForFIXP.xml`, at commit `d0b241b438ab61189da92db3056ca56146f1c25e`
  (2021-04-18).
- SHA-256: `e14417224cbd625ca21fab118ef8ac1776a0ad7c70799950e1d3e807f4dcdac1`, checked by
  `FixpSessionSchemaTest`.
- Copyright FIX Protocol Ltd. (FIX Trading Community), licensed under the Creative Commons
  Attribution-NoDerivatives 4.0 International Public License
  (<https://creativecommons.org/licenses/by-nd/4.0/>). The file carries no header of its own; this
  notice is its attribution. It is not modified: the venue's codec is generated from it at build
  time (`market-session/pom.xml`, execution `sbe-generate-fixp-session`), into the package
  `com.soliscode.market.session.fixp.sbe.session.generated` named by the build, not by the file.

Whether the classes generated from it may be distributed under BY-ND (they could be read as
adapted material) is open, to be confirmed before any distribution: T-0444. The venue's artifacts
are installed locally only.

Feature 042 (binary order entry), ADR 050, T-0432.
