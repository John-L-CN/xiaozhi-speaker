# capture-doubao-cookie.ps1
# Opens a separate Chrome/Edge window on this PC for Doubao web login, then reads the
# logged-in cookies (including HttpOnly) through the browser DevTools protocol and
# saves them to the speaker's Web admin (/api/doubao/tts/cookie).
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File capture-doubao-cookie.ps1 -Device http://192.168.1.5:8080
# Optional:
#   -Pin <web admin password>   (only if Web admin access password is enabled)
#   -Browser auto|chrome|msedge
#
# The script only talks to localhost (DevTools port) and the -Device address.

param(
    [string]$Device = "http://127.0.0.1:8080",
    [string]$Pin = "",
    [ValidateSet("auto", "chrome", "msedge")][string]$Browser = "auto",
    [int]$DebugPort = 9333,
    [int]$TimeoutSec = 300,
    [string]$StartUrl = "https://www.doubao.com/login",
    [string]$CookieDomain = "doubao.com"
)

$ErrorActionPreference = "Stop"
$script:ws = $null
$script:cdpId = 0

function Find-BrowserPath {
    $chrome = @(
        (Join-Path $env:ProgramFiles "Google\Chrome\Application\chrome.exe"),
        (Join-Path ${env:ProgramFiles(x86)} "Google\Chrome\Application\chrome.exe"),
        (Join-Path $env:LOCALAPPDATA "Google\Chrome\Application\chrome.exe")
    )
    $edge = @(
        (Join-Path ${env:ProgramFiles(x86)} "Microsoft\Edge\Application\msedge.exe"),
        (Join-Path $env:ProgramFiles "Microsoft\Edge\Application\msedge.exe"),
        (Join-Path $env:LOCALAPPDATA "Microsoft\Edge\Application\msedge.exe")
    )
    $list = @()
    if ($Browser -eq "chrome") { $list = $chrome }
    elseif ($Browser -eq "msedge") { $list = $edge }
    else { $list = $chrome + $edge }
    foreach ($p in $list) {
        if ($p -and (Test-Path -LiteralPath $p)) { return $p }
    }
    return ""
}

function Receive-Text([int]$timeoutMs) {
    $cts = New-Object System.Threading.CancellationTokenSource
    $cts.CancelAfter($timeoutMs)
    $buf = New-Object byte[] 131072
    $ms = New-Object System.IO.MemoryStream
    try {
        while ($true) {
            $seg = New-Object "System.ArraySegment[byte]" -ArgumentList (,$buf)
            $task = $script:ws.ReceiveAsync($seg, $cts.Token)
            if (-not $task.Wait($timeoutMs)) { return $null }
            $res = $task.Result
            $ms.Write($buf, 0, $res.Count)
            if ($res.EndOfMessage) { break }
        }
        return [System.Text.Encoding]::UTF8.GetString($ms.ToArray())
    } catch {
        return $null
    } finally {
        $ms.Dispose()
        $cts.Dispose()
    }
}

function Send-Cdp([string]$json) {
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($json)
    $seg = New-Object "System.ArraySegment[byte]" -ArgumentList (,$bytes)
    $task = $script:ws.SendAsync($seg, [System.Net.WebSockets.WebSocketMessageType]::Text, $true, [System.Threading.CancellationToken]::None)
    if (-not $task.Wait(10000)) { throw "CDP send timeout" }
}

function Get-AllCookies {
    $script:cdpId++
    $id = $script:cdpId
    Send-Cdp ('{"id":' + $id + ',"method":"Network.getAllCookies"}')
    $deadline = (Get-Date).AddSeconds(10)
    while ((Get-Date) -lt $deadline) {
        $txt = Receive-Text 3000
        if ($null -eq $txt) { continue }
        try { $obj = $txt | ConvertFrom-Json } catch { continue }
        if ($obj.id -ne $id) { continue }
        if ($obj.error) { return $null }
        return $obj.result.cookies
    }
    return $null
}

function Get-LoginCookie($cookies) {
    if ($null -eq $cookies) { return "" }
    $map = @{}
    $suffix = "." + $CookieDomain.ToLowerInvariant()
    foreach ($c in $cookies) {
        if ($null -eq $c) { continue }
        $name = [string]$c.name
        $value = [string]$c.value
        if (-not $name -or -not $value) { continue }
        $d = ([string]$c.domain).ToLowerInvariant().TrimStart(".")
        if ($d -ne $CookieDomain.ToLowerInvariant() -and -not $d.EndsWith($suffix)) { continue }
        $map[$name] = $value
    }
    if ($map.Count -eq 0) { return "" }
    $authKeys = @("sessionid", "sessionid_ss", "sid_tt", "sid_guard", "uid_tt", "uid_tt_ss")
    $hasAuth = $false
    foreach ($k in $authKeys) {
        if ($map.ContainsKey($k)) { $hasAuth = $true; break }
    }
    if (-not $hasAuth) { return "" }
    $parts = @()
    foreach ($k in ($map.Keys | Sort-Object)) {
        $parts += ($k + "=" + $map[$k])
    }
    return ($parts -join "; ")
}

function Save-CookieToDevice([string]$cookie, [string]$pin) {
    $url = $Device.TrimEnd("/") + "/api/doubao/tts/cookie"
    $body = @{ cookie = $cookie } | ConvertTo-Json -Compress
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($body)
    $headers = @{}
    if ($pin) { $headers["X-Admin-Pin"] = $pin }
    try {
        $r = Invoke-WebRequest -Uri $url -Method Post -Body $bytes -ContentType "application/json; charset=utf-8" -Headers $headers -UseBasicParsing -TimeoutSec 20
        $data = $null
        try { $data = $r.Content | ConvertFrom-Json } catch { }
        if ($data -and $data.ok) {
            return @{ ok = $true; hint = [string]$data.accountHint }
        }
        $msg = "HTTP " + [int]$r.StatusCode
        if ($data -and $data.msg) { $msg = [string]$data.msg }
        return @{ ok = $false; msg = $msg; auth = $false }
    } catch {
        $resp = $_.Exception.Response
        if ($resp -and [int]$resp.StatusCode -eq 401) {
            return @{ ok = $false; msg = "Web admin PIN required"; auth = $true }
        }
        return @{ ok = $false; msg = $_.Exception.Message; auth = $false }
    }
}

function Read-PinSilently {
    $sec = Read-Host "Web admin access password (PIN), then press Enter" -AsSecureString
    if ($null -eq $sec -or $sec.Length -eq 0) { return "" }
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)
    try {
        return [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    }
}

$browserPath = Find-BrowserPath
if (-not $browserPath) {
    Write-Host "Chrome or Edge was not found. Install one, or use the manual Copy as cURL method in the Web admin."
    exit 1
}

$profileDir = Join-Path $env:TEMP ("db-cookie-capture-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $profileDir | Out-Null
$proc = $null
$exitCode = 0
try {
    $browserArgs = @(
        "--remote-debugging-port=$DebugPort",
        "--remote-debugging-address=127.0.0.1",
        "--user-data-dir=$profileDir",
        "--no-first-run",
        "--no-default-browser-check",
        "--remote-allow-origins=*",
        "--new-window",
        $StartUrl
    )
    Write-Host "Opening a separate browser window for Doubao login..."
    Write-Host "Please log in to Doubao in that window. The script will save the cookies to $Device automatically."
    $proc = Start-Process -FilePath $browserPath -ArgumentList $browserArgs -PassThru

    $wsUrl = ""
    $waitUntil = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $waitUntil) {
        Start-Sleep -Milliseconds 800
        try {
            $list = Invoke-RestMethod -Uri ("http://127.0.0.1:" + $DebugPort + "/json/list") -UseBasicParsing -TimeoutSec 3
        } catch {
            continue
        }
        foreach ($t in @($list)) {
            if ($t.type -eq "page" -and $t.webSocketDebuggerUrl -and ([string]$t.url).Length -gt 0) {
                $wsUrl = [string]$t.webSocketDebuggerUrl
                break
            }
        }
        if ($wsUrl) { break }
    }
    if (-not $wsUrl) {
        Write-Host "Could not find the browser DevTools page target. Close other debugging browsers and retry."
        $exitCode = 1
        return
    }

    $script:ws = New-Object System.Net.WebSockets.ClientWebSocket
    $script:ws.Options.KeepAliveInterval = [TimeSpan]::FromSeconds(20)
    $ctsConnect = New-Object System.Threading.CancellationTokenSource
    $ctsConnect.CancelAfter(15000)
    $script:ws.ConnectAsync([Uri]$wsUrl, $ctsConnect.Token).Wait(15000) | Out-Null

    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $saved = $false
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 1500
        $cookies = Get-AllCookies
        $cookie = Get-LoginCookie $cookies
        if (-not $cookie) { continue }

        $res = Save-CookieToDevice $cookie $Pin
        if ($res.ok) {
            Write-Host ("Saved Doubao cookies to " + $Device + " (" + $res.hint + ")")
            $saved = $true
            break
        }
        if ($res.auth) {
            Write-Host "Web admin requires an access password."
            $Pin = Read-PinSilently
            if (-not $Pin) {
                Write-Host "No PIN entered."
                $exitCode = 1
                break
            }
            $res2 = Save-CookieToDevice $cookie $Pin
            if ($res2.ok) {
                Write-Host ("Saved Doubao cookies to " + $Device + " (" + $res2.hint + ")")
                $saved = $true
                break
            }
            Write-Host ("Save failed: " + $res2.msg)
            $exitCode = 1
            break
        }
        Write-Host ("Save failed: " + $res.msg)
        $exitCode = 1
        break
    }
    if (-not $saved -and $exitCode -eq 0) {
        Write-Host "Timed out waiting for Doubao login cookies."
        $exitCode = 1
    }
} catch {
    Write-Host ("Error: " + $_.Exception.Message)
    $exitCode = 1
} finally {
    try {
        if ($script:ws) {
            $script:ws.Abort()
            $script:ws.Dispose()
        }
    } catch { }
    try {
        if ($proc -and -not $proc.HasExited) {
            & taskkill.exe /PID $proc.Id /T /F 2>$null | Out-Null
        }
    } catch { }
    Start-Sleep -Milliseconds 600
    try {
        Remove-Item -LiteralPath $profileDir -Recurse -Force -ErrorAction SilentlyContinue
    } catch { }
}
exit $exitCode
