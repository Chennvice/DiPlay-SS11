param(
    [Parameter(Mandatory = $true)][string]$BtstackRoot,
    [Parameter(Mandatory = $true)][string]$Zig,
    [string]$OutputPath = (Join-Path $PSScriptRoot 'iap2-relay')
)
$ErrorActionPreference = 'Stop'
$BtstackRoot = (Resolve-Path -LiteralPath $BtstackRoot).Path
$Zig = (Resolve-Path -LiteralPath $Zig).Path
$revision = (& git -C $BtstackRoot rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0 -or $revision -ne '9edb5d82ea6ec4466a393415d65030929330acdf') {
    throw 'Use BTstack commit 9edb5d82ea6ec4466a393415d65030929330acdf.'
}

$build = Join-Path $PSScriptRoot '.build'
New-Item -Path $build -ItemType Directory -Force | Out-Null
$source = Join-Path $BtstackRoot 'src'
$posix = Join-Path $BtstackRoot 'platform/posix'
# The MediaTek STP character device carries HCI H4 without tty line settings.
$uart = [IO.File]::ReadAllText((Join-Path $posix 'btstack_uart_posix.c'))
$open = $uart.IndexOf('static int btstack_uart_posix_open(void)')
if ($open -lt 0) { throw 'Unexpected BTstack POSIX transport source.' }
$tty = $uart.IndexOf('    if (tcgetattr(fd,', $open)
if ($tty -lt 0) { throw 'Missing BTstack tty setup.' }
$callbacks = $uart.IndexOf('    // set up data_source', $tty)
if ($callbacks -lt 0) { throw 'Missing BTstack UART callbacks.' }
$adapter = Join-Path $build 'ss11_stp_uart.c'
[IO.File]::WriteAllText($adapter, $uart.Substring(0, $tty) +
    "    transport_data_source.source.fd = fd;" + [char]10 + [char]10 + $uart.Substring($callbacks))

$common = @('btstack_linked_list','btstack_memory','btstack_memory_pool','btstack_run_loop',
    'btstack_tlv','btstack_util','hci','hci_cmd','hci_dump','hci_transport_h4',
    'l2cap','l2cap_signaling','btstack_slip','ad_parser') |
    ForEach-Object { Join-Path $source "$_.c" }
$classic = @('btstack_link_key_db_tlv','rfcomm','sdp_client','sdp_client_rfcomm',
    'sdp_server','sdp_util','spp_server') |
    ForEach-Object { Join-Path $source "classic/$_.c" }
$compilerArgs = @('cc','-D_GNU_SOURCE','-target','aarch64-linux-musl','-static','-Os',
    '-ffunction-sections','-fdata-sections','-Wl,--gc-sections',
    '-I',$PSScriptRoot,'-I',$source,'-I',$posix,'-I',(Join-Path $BtstackRoot 'platform/embedded'),
    '-o',$OutputPath,(Join-Path $PSScriptRoot 'ss11_iap2_relay.c'),$adapter,
    (Join-Path $posix 'btstack_run_loop_posix.c'),(Join-Path $posix 'btstack_tlv_posix.c'))
& $Zig @compilerArgs @common @classic
if ($LASTEXITCODE -ne 0) { throw 'Failed to build the SS-11 native iAP2 relay.' }
Get-FileHash -LiteralPath $OutputPath
