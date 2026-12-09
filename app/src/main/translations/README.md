# Parked translations

`ar/strings.xml` is the Arabic translation this fork inherited from upstream. It is
88 entries behind the base string set (1598 / 1686) and nobody here can review
Arabic, so it is parked here rather than under `res/`, where the completeness check
would either fail the build or force unreviewed machine translation into the app.

Arabic devices fall back to English until the file is completed and moved back to
`app/src/main/res/values-ar/`.
