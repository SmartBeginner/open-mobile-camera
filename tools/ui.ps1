param([string]$Name, [string]$Proc = "OMC")
# Aciona um botão do OMC pela automação de acessibilidade, sem mexer no mouse.
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$h = (Get-Process $Proc | Where-Object MainWindowHandle -ne 0 | Select-Object -First 1).MainWindowHandle
$root = [Windows.Automation.AutomationElement]::FromHandle($h)
$c = New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::NameProperty, $Name)
$e = $root.FindFirst('Descendants', $c)
if (-not $e) { "nao achei: $Name"; exit 1 }
$p = $null
if ($e.TryGetCurrentPattern([Windows.Automation.TogglePattern]::Pattern, [ref]$p)) { $p.Toggle() }
elseif ($e.TryGetCurrentPattern([Windows.Automation.SelectionItemPattern]::Pattern, [ref]$p)) { $p.Select() }
elseif ($e.TryGetCurrentPattern([Windows.Automation.InvokePattern]::Pattern, [ref]$p)) { $p.Invoke() }
"ok: $Name"
