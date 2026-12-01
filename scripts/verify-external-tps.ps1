# Проверка панели "External TPS": сверяет прирост счётчика Gateway с числом отправленных транзакций.
# Запуск: powershell -ExecutionPolicy Bypass -File scripts/verify-external-tps.ps1

$ErrorActionPreference = 'Stop'

$prometheus = 'http://localhost:9090'
$simulator = 'http://localhost:8085/api/simulator/terminal/run'
$counterQuery = 'sum(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN"})'

function Get-Counter {
    param([string]$Query)
    $encoded = [uri]::EscapeDataString($Query)
    $response = Invoke-RestMethod "$prometheus/api/v1/query?query=$encoded"
    if (-not $response.data.result) { return 0 }
    return [double]$response.data.result[0].value[1]
}

Write-Host 'Замер абсолютного счётчика Gateway (uri="UNKNOWN") до прогона...'
$before = Get-Counter -Query $counterQuery
Write-Host "  было: $before"

Write-Host 'Запуск прогона: 400 транзакций, 30 TPS...'
$body = '{"count":400,"scenario":"normal","tps":30}'
$run = Invoke-RestMethod -Method Post -Uri $simulator -ContentType 'application/json' -Body $body

$tps = [math]::Round($run.totalSubmitted / ($run.elapsedMs / 1000.0), 1)
Write-Host "  прогон: отправлено $($run.totalSubmitted), факт $tps TPS, $($run.elapsedMs) мс"

Write-Host 'Ожидание скрейпа Prometheus (15 с) и замер после...'
Start-Sleep -Seconds 16
$after = Get-Counter -Query $counterQuery
Write-Host "  стало: $after"

$delta = $after - $before
Write-Host ''
Write-Host "Прирост счётчика: $delta"
Write-Host "Отправлено транзакций: $($run.totalSubmitted)"
if ($delta -eq $run.totalSubmitted) {
    Write-Host 'РЕЗУЛЬТАТ: совпадает 1:1 - панель показывает внешние транзакции точно' -ForegroundColor Green
} else {
    Write-Host "РЕЗУЛЬТАТ: расхождение $($delta - $run.totalSubmitted) - проверить фильтр" -ForegroundColor Yellow
}
