param([string]$Proc = "OMC")
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$h = (Get-Process $Proc | Where-Object MainWindowHandle -ne 0 | Select-Object -First 1).MainWindowHandle
$r = [Windows.Automation.AutomationElement]::FromHandle($h)
foreach ($id in 'StateText','StatsText','NoteText') { $e = $r.FindFirst('Descendants', (New-Object Windows.Automation.PropertyCondition([Windows.Automation.AutomationElement]::AutomationIdProperty, $id))); if ($e) { "  $id = $($e.Current.Name)" } }
