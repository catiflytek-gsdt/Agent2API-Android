$ErrorActionPreference = 'Stop'
$git = 'C:\Program Files\Git\cmd\git.exe'
$creds = ("protocol=https`nhost=github.com`n`n" | & $git credential fill 2>$null)
$tokenLine = ($creds | Where-Object { $_ -like 'password=*' } | Select-Object -First 1)
if (-not $tokenLine) { throw 'no token' }
$token = ([string]$tokenLine).Substring(9).Trim()
if (-not $token) { throw 'empty token' }
Write-Host ("token length: " + $token.Length)

$bodyText = [System.IO.File]::ReadAllText((Join-Path $PSScriptRoot 'pr-body.md'), [System.Text.Encoding]::UTF8)
$payload = @{
    title = 'feat(plugins): zcode model captcha pool manager (stats/claim config/push/cancel + Aliyun slider)'
    head  = 'OCE-MTXF:feat/android-app'
    base  = 'main'
    body  = $bodyText
} | ConvertTo-Json -Depth 5
$bytes = [System.Text.Encoding]::UTF8.GetBytes($payload)

$headers = @{
    Authorization = "token $token"
    Accept = 'application/vnd.github+json'
    'User-Agent' = 'agent2api-android'
}
$r = Invoke-RestMethod -Method Post -Uri 'https://api.github.com/repos/logictech-gsdt/Agent2API-Android/pulls' -Headers $headers -Body $bytes -ContentType 'application/json; charset=utf-8'
Write-Host ("PR #" + $r.number + " " + $r.html_url + " state=" + $r.state + " head=" + $r.head.sha.Substring(0,10))
Start-Sleep -Seconds 4
$pr = Invoke-RestMethod -Uri ("https://api.github.com/repos/logictech-gsdt/Agent2API-Android/pulls/" + $r.number) -Headers $headers
Write-Host ("mergeable=" + $pr.mergeable + " state=" + $pr.mergeable_state + " commits=" + $pr.commits + " files=" + $pr.changed_files)
