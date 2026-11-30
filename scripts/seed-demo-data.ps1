#Requires -Version 5.1
<#
.SYNOPSIS
  Adds a small, realistic demo dataset (10 shipments, 30 tracking events) to an EXISTING LogiPulse tenant on a
  local backend, then verifies the result with read-only API requests.

.DESCRIPTION
  Before you start you need a running backend and a tenant with an API key. This script never creates a tenant:
  create one first with the bootstrap command in the main README ("Create a tenant and its first API key").

  What it sends: one POST /v1/events batch with a stable Idempotency-Key. Event times are relative to the start of
  the current UTC hour, so the data looks recent whenever you run it. The data describes 10 shipments in seven
  different states, and about 10-20 seconds later the exception worker opens 4 exceptions (2 STALLED, 1 LATE,
  1 ANOMALY).

  Safety:
  - The API key is read with a hidden prompt (or passed as a SecureString), kept only in memory, sent only in the
    X-API-Key header, never printed, saved or logged. Only its non-secret prefix (lp_ + 8 hex) is shown.
  - Only a backend on this machine is accepted: http://localhost, http://127.0.0.1 or http://[::1].
  - Nothing is sent until you confirm, after the script has shown the tenant, the backend and what it will add.
  - If any of the 10 demo shipment references already exists for the tenant, nothing is sent ("already seeded").
    Re-running is therefore safe; the stable Idempotency-Key is a second guard (an identical request is replayed,
    a different one is refused with 409).
  - It never deletes, resets or modifies existing data and never creates tenants. Tracking events cannot be
    deleted through the API, so the demo data stays in that tenant: use a tenant meant for demos.

  Exit codes: 0 = seeded and verified; 1 = an error or a failed check; 2 = nothing was sent (dry run, declined,
  already seeded, or a check before sending failed).

.PARAMETER BaseUrl
  The backend, by default http://localhost:8080. Only localhost, 127.0.0.1 and [::1] are accepted.

.PARAMETER RefPrefix
  Prefix of the 10 shipment references (default DEMO-, giving DEMO-1001 ... DEMO-1010). Use another prefix to add a
  second, independent set to the same tenant. Letters, digits and '-' only, at most 20 characters.

.PARAMETER DryRun
  Show the events that would be sent and the expected results. Sends nothing, needs no API key.

.PARAMETER ApiKey
  For automation only: the key as a SecureString (never plain text). Without it the script asks for the key with a
  hidden prompt.

.PARAMETER ConfirmTenantName
  For automation only: confirms sending when it equals the tenant's name exactly. Without it the script asks you to
  type "yes".

.EXAMPLE
  .\scripts\seed-demo-data.ps1 -DryRun

.EXAMPLE
  .\scripts\seed-demo-data.ps1
#>
[CmdletBinding()]
param(
  [string]$BaseUrl = 'http://localhost:8080',
  [string]$RefPrefix = 'DEMO-',
  [switch]$DryRun,
  [System.Security.SecureString]$ApiKey,
  [string]$ConfirmTenantName
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 2.0

# Read here: inside a function $PSBoundParameters holds that function's own parameters, not the script's.
$ConfirmTenantNameGiven = $PSBoundParameters.ContainsKey('ConfirmTenantName')
$DatasetVersion = 'v1'
$StatusOk = 0
$StatusFailed = 1
$StatusNothingSent = 2

function Say([string]$text, [string]$color = '') {
  if ($color) { Write-Host $text -ForegroundColor $color } else { Write-Host $text }
}

# ------------------------------------------------------------------ input checks (before anything else)
$BaseUrl = $BaseUrl.TrimEnd('/')
if ($BaseUrl -notmatch '^http://(localhost|127\.0\.0\.1|\[::1\]):\d{1,5}$') {
  Say 'Refused: -BaseUrl must be http://localhost:<port>, http://127.0.0.1:<port> or http://[::1]:<port>. The API key is never sent anywhere else.' Red
  exit $StatusNothingSent
}
if ($RefPrefix -notmatch '^[A-Za-z0-9-]{1,20}$') {
  Say 'Refused: -RefPrefix may contain only letters, digits and "-", at most 20 characters.' Red
  exit $StatusNothingSent
}
$IdempotencyKey = "logipulse-demo-$DatasetVersion-$RefPrefix"

# ------------------------------------------------------------------ the dataset (times relative to the anchor)
# Anchor: the start of the current UTC hour. Every event lies at least one hour before it, so all are in the past.
$now = [DateTime]::UtcNow
$Anchor = New-Object DateTime ($now.Year, $now.Month, $now.Day, $now.Hour, 0, 0, [DateTimeKind]::Utc)
function Stamp([int]$minutes) { return $Anchor.AddMinutes($minutes).ToString("yyyy-MM-dd'T'HH:mm:ss'Z'") }
function Hrs([double]$hours) { return [int]($hours * 60) }

# Each event: suffix, type, offset (minutes from the anchor), location, optional ETA offset, optional payload.
$EventSpecs = @(
  @('1001', 'LABEL_CREATED',       (Hrs -74),    $null,                   $null,    $null),
  @('1001', 'PICKED_UP',           (Hrs -68),    'Bengaluru Hub',         $null,    $null),
  @('1001', 'ARRIVED_AT_FACILITY', (Hrs -56),    'Hyderabad Sort Center', $null,    $null),
  @('1001', 'DEPARTED_FACILITY',   (Hrs -52),    'Hyderabad Sort Center', $null,    $null),
  @('1001', 'OUT_FOR_DELIVERY',    (Hrs -30.5),  'Hyderabad',             (Hrs -22),  $null),
  @('1001', 'DELIVERED',           (Hrs -24.75), 'Hyderabad',             $null,    $null),
  @('1002', 'LABEL_CREATED',       (Hrs -24),    $null,                   $null,    $null),
  @('1002', 'PICKED_UP',           (Hrs -18),    'Bengaluru Hub',         (Hrs 56),   $null),
  @('1002', 'IN_TRANSIT',          (Hrs -4),     'NH44 Linehaul',         $null,    $null),
  @('1003', 'PICKED_UP',           (Hrs -14),    'Chennai Hub',           $null,    $null),
  @('1003', 'OUT_FOR_DELIVERY',    (Hrs -2),     'Chennai',               (Hrs 7),    $null),
  @('1004', 'LABEL_CREATED',       (Hrs -145),   $null,                   $null,    $null),
  @('1004', 'PICKED_UP',           (Hrs -139),   'Pune Hub',              $null,    $null),
  @('1004', 'ARRIVED_AT_FACILITY', (Hrs -126),   'Mumbai Gateway',        $null,    $null),
  @('1005', 'PICKED_UP',           (Hrs -72),    'Delhi Hub',             (Hrs -16),  $null),
  @('1005', 'IN_TRANSIT',          (Hrs -12),    'Jaipur Linehaul',       $null,    $null),
  @('1006', 'PICKED_UP',           (Hrs -49),    'Kolkata Hub',           $null,    $null),
  @('1006', 'EXCEPTION',           (Hrs -40),    'Kolkata',               $null,    @{ reason = 'Address not found' }),
  @('1007', 'PICKED_UP',           (Hrs -73),    'Ahmedabad Hub',         $null,    $null),
  @('1007', 'OUT_FOR_DELIVERY',    (Hrs -51),    'Ahmedabad',             $null,    $null),
  @('1007', 'DELIVERED',           (Hrs -46),    'Ahmedabad',             $null,    $null),
  @('1007', 'ARRIVED_AT_FACILITY', (Hrs -26),    'Ahmedabad Hub',         $null,    $null),
  @('1008', 'PICKED_UP',           (Hrs -120),   'Kochi Hub',             $null,    $null),
  @('1008', 'DELIVERY_ATTEMPTED',  (Hrs -91),    'Kochi',                 $null,    $null),
  @('1008', 'RETURN_INITIATED',    (Hrs -73),    'Kochi',                 $null,    $null),
  @('1008', 'RETURNED',            (Hrs -23),    'Kochi Hub',             $null,    $null),
  @('1009', 'PICKED_UP',           (Hrs -27),    'Bengaluru Hub',         $null,    $null),
  @('1009', 'OUT_FOR_DELIVERY',    (Hrs -7),     'Bengaluru',             $null,    $null),
  @('1009', 'DELIVERY_ATTEMPTED',  (Hrs -2.5),   'Bengaluru',             $null,    $null),
  @('1010', 'LABEL_CREATED',       (Hrs -1),     $null,                   $null,    $null)
)

# Expected projection per shipment (offsets in minutes from the anchor; $null = no ETA).
$Expected = @(
  @{ Suffix = '1001'; State = 'DELIVERED';        Since = (Hrs -24.75); Eta = (Hrs -22); First = (Hrs -74);  Last = (Hrs -24.75); Events = 6; Ignored = 0 },
  @{ Suffix = '1002'; State = 'IN_TRANSIT';       Since = (Hrs -18);    Eta = (Hrs 56);  First = (Hrs -24);  Last = (Hrs -4);     Events = 3; Ignored = 0 },
  @{ Suffix = '1003'; State = 'OUT_FOR_DELIVERY'; Since = (Hrs -2);     Eta = (Hrs 7);   First = (Hrs -14);  Last = (Hrs -2);     Events = 2; Ignored = 0 },
  @{ Suffix = '1004'; State = 'IN_TRANSIT';       Since = (Hrs -139);   Eta = $null;   First = (Hrs -145); Last = (Hrs -126);   Events = 3; Ignored = 0 },
  @{ Suffix = '1005'; State = 'IN_TRANSIT';       Since = (Hrs -72);    Eta = (Hrs -16); First = (Hrs -72);  Last = (Hrs -12);    Events = 2; Ignored = 0 },
  @{ Suffix = '1006'; State = 'EXCEPTION';        Since = (Hrs -40);    Eta = $null;   First = (Hrs -49);  Last = (Hrs -40);    Events = 2; Ignored = 0 },
  @{ Suffix = '1007'; State = 'DELIVERED';        Since = (Hrs -46);    Eta = $null;   First = (Hrs -73);  Last = (Hrs -26);    Events = 4; Ignored = 1 },
  @{ Suffix = '1008'; State = 'RETURNED';         Since = (Hrs -23);    Eta = $null;   First = (Hrs -120); Last = (Hrs -23);    Events = 4; Ignored = 0 },
  @{ Suffix = '1009'; State = 'DELIVERY_FAILED';  Since = (Hrs -2.5);   Eta = $null;   First = (Hrs -27);  Last = (Hrs -2.5);   Events = 3; Ignored = 0 },
  @{ Suffix = '1010'; State = 'LABEL_CREATED';    Since = (Hrs -1);     Eta = $null;   First = (Hrs -1);   Last = (Hrs -1);     Events = 1; Ignored = 0 }
)
# Exceptions the worker opens with the default thresholds (stalled in transit 48 h, in exception 24 h, late grace
# 60 min). These hold for 8 hours after the anchor: DEMO-1003's ETA is 7 hours after it, so it becomes LATE after 8
# hours (ETA plus 1 hour of grace) and STALLED after 10 hours (12 hours out for delivery).
$ExpectedExceptions = @{ '1004' = 'STALLED'; '1005' = 'LATE'; '1006' = 'STALLED'; '1007' = 'ANOMALY' }

$Refs = @($Expected | ForEach-Object { "$RefPrefix$($_.Suffix)" })
$events = foreach ($spec in $EventSpecs) {
  $item = [ordered]@{ shipmentRef = "$RefPrefix$($spec[0])"; eventType = $spec[1]; occurredAt = (Stamp $spec[2]) }
  if ($spec[3]) { $item.location = $spec[3] }
  $payload = [ordered]@{}
  if ($null -ne $spec[4]) { $payload.estimatedDeliveryAt = (Stamp $spec[4]) }
  if ($spec[5]) { foreach ($k in $spec[5].Keys) { $payload[$k] = $spec[5][$k] } }
  if ($payload.Count -gt 0) { $item.payload = $payload }
  $item
}
$Body = ([ordered]@{ events = @($events) } | ConvertTo-Json -Depth 5 -Compress)

function Show-Plan {
  Say ("Anchor (start of the current UTC hour): {0}" -f (Stamp 0))
  Say ("Shipments: {0}  |  events: {1}  |  Idempotency-Key: {2}" -f $Refs.Count, @($events).Count, $IdempotencyKey)
  Say ''
  Say 'Ref          Expected state      Exception   Events'
  foreach ($e in $Expected) {
    $ex = '-'; if ($ExpectedExceptions.ContainsKey($e.Suffix)) { $ex = $ExpectedExceptions[$e.Suffix] }
    Say ("{0,-12} {1,-19} {2,-11} {3}{4}" -f "$RefPrefix$($e.Suffix)", $e.State, $ex, $e.Events, $(if ($e.Ignored) { " ($($e.Ignored) not applied)" } else { '' }))
  }
}

if ($DryRun) {
  Say '== Dry run: nothing is sent and no API key is needed.' Cyan
  Show-Plan
  Say ''
  Say 'Events (in the order sent; the backend orders them by occurredAt):'
  foreach ($e in $events) {
    $extra = ''
    if ($e.Contains('payload')) { $extra = ' ' + ($e.payload | ConvertTo-Json -Compress) }
    Say ("  {0,-12} {1,-20} {2}  {3}{4}" -f $e.shipmentRef, $e.eventType, $e.occurredAt, $(if ($e.Contains('location')) { $e.location } else { '' }), $extra)
  }
  exit $StatusNothingSent
}

# ------------------------------------------------------------------ HTTP
Add-Type -AssemblyName System.Net.Http
$client = New-Object System.Net.Http.HttpClient
$client.Timeout = [TimeSpan]::FromSeconds(30)
$script:Key = $null

function Invoke-Api([string]$Method, [string]$Path, [string]$JsonBody = $null, [hashtable]$Headers = @{}, [switch]$NoKey) {
  $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::new($Method), $BaseUrl + $Path)
  try {
    if (-not $NoKey) { [void]$request.Headers.TryAddWithoutValidation('X-API-Key', $script:Key) }
    foreach ($name in $Headers.Keys) { [void]$request.Headers.TryAddWithoutValidation($name, [string]$Headers[$name]) }
    if ($JsonBody) { $request.Content = [System.Net.Http.StringContent]::new($JsonBody, [Text.Encoding]::UTF8, 'application/json') }
    $response = $client.SendAsync($request).GetAwaiter().GetResult()
    $text = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    $values = $null; $replayed = $null
    if ($response.Headers.TryGetValues('Idempotent-Replayed', [ref]$values)) { $replayed = @($values)[0] }
    $json = $null
    if ($text) { try { $json = $text | ConvertFrom-Json } catch { $json = $null } }
    return [pscustomobject]@{ Status = [int]$response.StatusCode; Json = $json; Replayed = $replayed; Text = $text }
  }
  finally { $request.Dispose() }
}

function Utc($value) {
  if ($null -eq $value) { return $null }
  if ($value -is [datetime]) { return $value.ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'") }
  return [DateTimeOffset]::Parse([string]$value, [Globalization.CultureInfo]::InvariantCulture).UtcDateTime.ToString("yyyy-MM-dd'T'HH:mm:ss'Z'")
}

function Detail($json) {
  if ($json -and ($json.PSObject.Properties.Name -contains 'detail')) { return [string]$json.detail }
  return ''
}

$failures = 0
function Check([string]$name, [bool]$ok, [string]$detail) {
  if ($ok) { Say "[PASS] $name - $detail" Green } else { $script:failures++; Say "[FAIL] $name - $detail" Red }
}

# Every step; returns the exit code. Nothing in here writes to the pipeline except the final return value.
function Invoke-Seed {
  # ---------------------------------------------------------------- 1. backend reachable (no key needed)
  try { $health = Invoke-Api 'GET' '/actuator/health' -NoKey }
  catch { Say "Cannot reach $BaseUrl ($($_.Exception.Message)). Is the backend running? Nothing was sent." Red; return $StatusNothingSent }
  if ($health.Status -ne 200) { Say "The backend at $BaseUrl answered HTTP $($health.Status) to its health check. Nothing was sent." Red; return $StatusNothingSent }

  # ---------------------------------------------------------------- 2. key (hidden prompt or SecureString)
  Say 'This adds demo data to an EXISTING tenant. Create the tenant and its first key first (see the README).'
  $secure = $ApiKey
  $prompted = $false
  if ($null -eq $secure) { $secure = Read-Host -AsSecureString 'API key of the tenant (input is hidden)'; $prompted = $true }
  $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
  try { $script:Key = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) }
  finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    if ($prompted) { $secure.Dispose() } # only our own; a caller's -ApiKey stays theirs
  }
  if ($script:Key -notmatch '^lp_[0-9a-f]{8}_[A-Za-z0-9_-]{43}$') {
    Say 'That is not a well-formed LogiPulse API key (the value is not shown). Nothing was sent.' Red
    return $StatusNothingSent
  }

  # ---------------------------------------------------------------- 3. tenant (read-only)
  $tenant = Invoke-Api 'GET' '/v1/tenant'
  if ($tenant.Status -eq 401) { Say 'The API did not accept this key (401: unknown or revoked). Nothing was sent.' Red; return $StatusNothingSent }
  if ($tenant.Status -ne 200) { Say "GET /v1/tenant answered HTTP $($tenant.Status). Nothing was sent." Red; return $StatusNothingSent }
  $tenantName = [string]$tenant.Json.name

  # ---------------------------------------------------------------- 4. already seeded? (read-only)
  $existing = @()
  foreach ($ref in $Refs) {
    $r = Invoke-Api 'GET' "/v1/shipments/$ref"
    if ($r.Status -eq 200) { $existing += $ref }
    elseif ($r.Status -ne 404) { Say "GET /v1/shipments/$ref answered HTTP $($r.Status). Nothing was sent." Red; return $StatusNothingSent }
  }

  Say ''
  Say "Backend: $BaseUrl"
  Say ("Tenant:  {0} (key {1}, the rest of the key is never shown)" -f $tenantName, $script:Key.Substring(0, 11))
  if ($existing.Count -gt 0) {
    Say ("Already seeded: {0} of the demo shipments exist for this tenant ({1}). Nothing was sent. Use -RefPrefix for another set." -f $existing.Count, ($existing -join ', ')) Yellow
    return $StatusNothingSent
  }
  Show-Plan
  Say ''
  Say 'This permanently adds these shipments and events to the tenant above (tracking events cannot be deleted).' Yellow

  # ---------------------------------------------------------------- 5. explicit confirmation
  if ($ConfirmTenantNameGiven) {
    if ($ConfirmTenantName -cne $tenantName) { Say "-ConfirmTenantName does not match the tenant's name. Nothing was sent." Red; return $StatusNothingSent }
    Say "Confirmed by -ConfirmTenantName."
  }
  else {
    $answer = Read-Host "Type yes to send the demo data to tenant '$tenantName'"
    if ($answer -cne 'yes') { Say 'Not confirmed. Nothing was sent.' Yellow; return $StatusNothingSent }
  }

  # ---------------------------------------------------------------- 6. the only write
  Say ''; Say "== POST /v1/events (Idempotency-Key: $IdempotencyKey)" Cyan
  $post = Invoke-Api 'POST' '/v1/events' $Body @{ 'Idempotency-Key' = $IdempotencyKey }
  if ($post.Status -eq 409) {
    Say 'Refused with 409: this Idempotency-Key was already used for a different batch (an earlier run in another hour, or another dataset). Nothing new was stored.' Yellow
    return $StatusNothingSent
  }
  if ($post.Status -ne 200) { Say ("Ingestion failed: HTTP {0}. {1} Nothing was stored (the batch is all or nothing)." -f $post.Status, (Detail $post.Json)) Red; return $StatusFailed }
  $j = $post.Json
  Check 'Ingestion' ($j.created -eq 30 -and $j.duplicates -eq 0 -and $j.shipmentsCreated -eq 10) ("created {0}, duplicates {1}, new shipments {2}, replayed {3}" -f $j.created, $j.duplicates, $j.shipmentsCreated, $post.Replayed)

  # ---------------------------------------------------------------- 7. verify (read-only)
  Say ''; Say '== Shipments' Cyan
  foreach ($e in $Expected) {
    $ref = "$RefPrefix$($e.Suffix)"
    $v = (Invoke-Api 'GET' "/v1/shipments/$ref").Json
    $eta = $null; if ($null -ne $e.Eta) { $eta = Stamp $e.Eta }
    $ok = $v -and ($v.state -eq $e.State) -and ((Utc $v.stateSince) -eq (Stamp $e.Since)) -and ((Utc $v.expectedDeliveryAt) -eq $eta) -and
      ((Utc $v.firstOccurredAt) -eq (Stamp $e.First)) -and ((Utc $v.lastOccurredAt) -eq (Stamp $e.Last)) -and ([int]$v.eventCount -eq $e.Events) -and ([int]$v.ignoredEventCount -eq $e.Ignored)
    $got = '(not found)'
    if ($v) { $got = "{0} since {1}, {2} events ({3} not applied)" -f $v.state, (Utc $v.stateSince), $v.eventCount, $v.ignoredEventCount }
    Check $ref $ok $got
  }

  Say ''; Say '== Exceptions (the worker runs every ~10 s; waiting up to 60 s)' Cyan
  $deadline = (Get-Date).AddSeconds(60)
  do {
    $found = @{}
    foreach ($e in $Expected) {
      $ref = "$RefPrefix$($e.Suffix)"
      $list = (Invoke-Api 'GET' "/v1/exceptions?status=ALL&shipmentRef=$ref&size=100").Json
      $types = @(@($list.content) | Where-Object { $_ } | ForEach-Object { "$($_.type)/$($_.status)" })
      if ($types.Count -gt 0) { $found[$e.Suffix] = ($types -join ',') }
    }
    $done = $true
    foreach ($s in $ExpectedExceptions.Keys) { if (-not $found.ContainsKey($s)) { $done = $false } }
    if ($done) { break }
    Start-Sleep -Seconds 3
  } while ((Get-Date) -lt $deadline)
  foreach ($e in $Expected) {
    $want = 'none'; if ($ExpectedExceptions.ContainsKey($e.Suffix)) { $want = "$($ExpectedExceptions[$e.Suffix])/OPEN" }
    $have = 'none'; if ($found.ContainsKey($e.Suffix)) { $have = $found[$e.Suffix] }
    Check "$RefPrefix$($e.Suffix) exceptions" ($have -eq $want) "found $have, expected $want"
  }
  if (-not $done) { Say 'Hint: missing exceptions usually mean the exception worker is disabled or its thresholds differ from the defaults.' Yellow }

  Say ''
  if ($script:failures -eq 0) { Say "Done: demo data added to '$tenantName' and verified." Green; return $StatusOk }
  Say "Done with $($script:failures) failed check(s). The data that was stored stays; see the lines above." Red
  return $StatusFailed
}

$exitCode = $StatusFailed
try {
  $exitCode = Invoke-Seed
}
catch {
  Say ("Stopped: {0}" -f $_.Exception.Message) Red
  $exitCode = $StatusFailed
}
finally {
  $script:Key = $null
  if ($client) { $client.Dispose() }
  [GC]::Collect()
}
exit $exitCode
