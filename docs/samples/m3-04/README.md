# M3-04 ADIF writer samples

These are synthetic, writer-level examples with no user records or secrets. `synthetic.adi` is ASCII and covers a minute-precision time, CRLF multiline text, an APP field, and a renumbered USERDEF declaration. `synthetic.adx` is UTF-8 and additionally covers ordinary and international text, an international multiline value, an APP field of type `I`, and USERDEF fields of types `E` and `I`. `AdifWriterTest.publishedSyntheticSamplesRemainReproducible` recreates both files with `AdifWriter` and compares their bytes.

On 2026-10-23, `synthetic.adx` validated against both official ADIF 3.1.8 schemas, [adx318.xsd](https://www.adif.org.uk/318/adx318.xsd) and [adx318generic.xsd](https://www.adif.org.uk/318/adx318generic.xsd), using .NET XML Schema validation. Neither schema imports or includes another file. The version-specific schema is the relevant export check; the generic schema also accepts deprecated import forms. The official schemas contain a regular-expression lookahead that the JDK XML Schema validator cannot compile, so these samples use the .NET validator. The XSD itself notes that it does not check every cross-field USERDEF/APP rule; the writer tests cover some of those constraints separately.

To repeat validation, download either official XSD to a local path and run `./docs/samples/m3-04/validate-adx.ps1 -SchemaPath <local-xsd-path>` from the repository root. The script validates `synthetic.adx` against the supplied schema and reports `VALID` or fails with a schema/instance error.

These samples have **not** been imported into or exported from N1MM Logger+ or any other third-party logger. Schema validation and writer tests do not establish third-party compatibility.
