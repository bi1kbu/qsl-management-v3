param(
    [Parameter(Mandatory = $true)]
    [string] $SchemaPath,
    [string] $DocumentPath = 'docs/samples/m3-04/synthetic.adx'
)

$ErrorActionPreference = 'Stop'
$sample = (Resolve-Path -LiteralPath $DocumentPath).Path
$schema = (Resolve-Path -LiteralPath $SchemaPath).Path
$settings = [System.Xml.XmlReaderSettings]::new()
$settings.ValidationType = [System.Xml.ValidationType]::Schema
$settings.Schemas.Add($null, $schema) | Out-Null
$settings.ValidationFlags = [System.Xml.Schema.XmlSchemaValidationFlags]::ReportValidationWarnings
$settings.add_ValidationEventHandler({
    param($sender, $eventArgs)
    throw [System.Exception]::new($eventArgs.Message)
})
$reader = [System.Xml.XmlReader]::Create($sample, $settings)
try {
    while ($reader.Read()) {}
    Write-Output "VALID $SchemaPath"
} finally {
    $reader.Dispose()
}
