# Retry a Gradle run (up to 3 attempts, waits 30 s then 90 s) only when a dependency server answered 429/5xx or the
# network failed; a compile error or a failing test fails at once. Leaves the last attempt's output in $global:GradleOut
# and its exit code in $global:GradleCode. GRADLE_RETRY_WAIT_TEST shortens the waits for local tests.
function Invoke-GradleRetry {
  param([string[]]$GradleArgs, [switch]$Quiet, [string]$LogFile)
  $good = 'Received status code (429|5[0-9][0-9])|Could not GET|Could not HEAD|Connection reset|Read timed out|connect timed out|Could not resolve all .*(dependencies|artifacts)'
  $bad = 'Compilation error|e: file:|There were failing tests|Test > .* FAILED'
  $waits = @(30, 90)
  for ($attempt = 1; $attempt -le 3; $attempt++) {
    $buf = New-Object System.Collections.Generic.List[string]
    $show = { $s = "$_"; $buf.Add($s); if (-not $Quiet) { Write-Host $s } }
    if ($LogFile) { & ./gradlew.bat @GradleArgs 2>&1 | Tee-Object -FilePath $LogFile | ForEach-Object $show }
    else { & ./gradlew.bat @GradleArgs 2>&1 | ForEach-Object $show }
    $global:GradleCode = $LASTEXITCODE
    $global:GradleOut = ($buf -join "`n") + "`n"
    if ($global:GradleCode -eq 0) { return }
    $isBusy = $global:GradleOut | Select-String -CaseSensitive -Pattern $good -Quiet
    $isReal = $global:GradleOut | Select-String -CaseSensitive -Pattern $bad -Quiet
    if ($attempt -ge 3 -or -not $isBusy -or $isReal) { return }
    $wait = if ($env:GRADLE_RETRY_WAIT_TEST) { [int]$env:GRADLE_RETRY_WAIT_TEST } else { $waits[$attempt - 1] }
    Write-Host "::warning::Gradle failed on a dependency server or network error (attempt $attempt of 3); retrying in $wait s"
    Start-Sleep -Seconds $wait
  }
}
