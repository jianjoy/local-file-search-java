$dest = "c:\Users\zhouj\.m2\repository\org\xerial\sqlite-jdbc\3.45.3.0"
New-Item -ItemType Directory -Force -Path $dest | Out-Null
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$url = "https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.45.3.0/sqlite-jdbc-3.45.3.0.jar"
$jar = "$dest\sqlite-jdbc-3.45.3.0.jar"
$pom = "$dest\sqlite-jdbc-3.45.3.0.pom"
$urlPom = "https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.45.3.0/sqlite-jdbc-3.45.3.0.pom"

$wc = New-Object Net.WebClient
try {
    $wc.DownloadFile($url, $jar)
    Write-Host "JAR downloaded: $jar ($(([IO.FileInfo]$jar).Length) bytes)"
} catch {
    Write-Host "JAR download FAILED: $_"
    exit 1
}
try {
    $wc.DownloadFile($urlPom, $pom)
    Write-Host "POM downloaded"
} catch {
    Write-Host "POM download failed (non-fatal): $_"
}
