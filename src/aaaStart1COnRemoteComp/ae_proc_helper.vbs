Option Explicit

' Локальный помощник для наблюдения за процессами 1С на самом сервере.
' Запускается через cscript.exe (обычно на сервере его стартует PsExec).
' Использует только локальный WMI и печатает результат в виде строк key=value.
'
' Команды:
'   list <имя образа>   — PID и командная строка процессов;
'   children <PID>      — дочерние процессы указанного PID;
'   metrics <PID>       — CPU, память, потоки, дескрипторы и счётчики I/O;
'   exists <PID>        — есть ли процесс с указанным PID;
'   terminate <PID>     — завершить процесс.

On Error Resume Next

Dim action, svc, items, p, pidText, pid, count, q

If WScript.Arguments.Count = 0 Then
    Fail "no action", 2
End If
action = LCase(WScript.Arguments(0))

WScript.Echo "BEGIN"
Set svc = GetObject("winmgmts:{impersonationLevel=impersonate}!\\.\root\cimv2")
If Err.Number <> 0 Then
    Fail "WMI connect: " & Err.Number & " " & Err.Description, 2
End If
Err.Clear

If action = "list" Then
    If WScript.Arguments.Count < 2 Then Fail "list: process name expected", 2
    q = "SELECT ProcessId, CommandLine FROM Win32_Process WHERE Name='" & _
        EscapeWql(WScript.Arguments(1)) & "'"
    Set items = svc.ExecQuery(q)
    If Err.Number <> 0 Then Fail "list query: " & Err.Number & " " & Err.Description, 3
    count = 0
    For Each p In items
        count = count + 1
        WScript.Echo "PID=" & p.ProcessId
        WScript.Echo "CMD=" & OneLine(p.CommandLine)
        WScript.Echo "END"
    Next
    If Err.Number <> 0 Then Fail "list enumerate: " & Err.Number & " " & Err.Description, 3
    WScript.Echo "COUNT=" & count

ElseIf action = "children" Then
    If WScript.Arguments.Count < 2 Then Fail "children: pid expected", 2
    pid = ParsePid(WScript.Arguments(1))
    q = "SELECT ProcessId, CommandLine FROM Win32_Process WHERE ParentProcessId=" & pid
    Set items = svc.ExecQuery(q)
    If Err.Number <> 0 Then Fail "children query: " & Err.Number & " " & Err.Description, 3
    count = 0
    For Each p In items
        count = count + 1
        WScript.Echo "PID=" & p.ProcessId
        WScript.Echo "CMD=" & OneLine(p.CommandLine)
        WScript.Echo "END"
    Next
    If Err.Number <> 0 Then Fail "children enumerate: " & Err.Number & " " & Err.Description, 3
    WScript.Echo "COUNT=" & count

ElseIf action = "metrics" Then
    If WScript.Arguments.Count < 2 Then Fail "metrics: pid expected", 2
    pid = ParsePid(WScript.Arguments(1))
    q = "SELECT ProcessId, KernelModeTime, UserModeTime, WorkingSetSize, " & _
        "PageFileUsage, ThreadCount, HandleCount, ReadTransferCount, " & _
        "WriteTransferCount FROM Win32_Process WHERE ProcessId=" & pid
    Set items = svc.ExecQuery(q)
    If Err.Number <> 0 Then Fail "metrics query: " & Err.Number & " " & Err.Description, 3
    count = 0
    For Each p In items
        count = count + 1
        WScript.Echo "FOUND=1"
        WScript.Echo "PID=" & p.ProcessId
        WScript.Echo "KERNEL=" & Num(p.KernelModeTime)
        WScript.Echo "USER=" & Num(p.UserModeTime)
        WScript.Echo "WS=" & Num(p.WorkingSetSize)
        WScript.Echo "PF=" & Num(p.PageFileUsage)
        WScript.Echo "TH=" & Num(p.ThreadCount)
        WScript.Echo "HD=" & Num(p.HandleCount)
        WScript.Echo "RB=" & Num(p.ReadTransferCount)
        WScript.Echo "WB=" & Num(p.WriteTransferCount)
    Next
    If Err.Number <> 0 Then Fail "metrics enumerate: " & Err.Number & " " & Err.Description, 3
    If count = 0 Then WScript.Echo "FOUND=0"

ElseIf action = "exists" Then
    If WScript.Arguments.Count < 2 Then Fail "exists: pid expected", 2
    pid = ParsePid(WScript.Arguments(1))
    Set items = svc.ExecQuery("SELECT ProcessId FROM Win32_Process WHERE ProcessId=" & pid)
    If Err.Number <> 0 Then Fail "exists query: " & Err.Number & " " & Err.Description, 3
    count = 0
    For Each p In items
        count = count + 1
    Next
    If Err.Number <> 0 Then Fail "exists enumerate: " & Err.Number & " " & Err.Description, 3
    If count > 0 Then
        WScript.Echo "FOUND=1"
    Else
        WScript.Echo "FOUND=0"
    End If

ElseIf action = "terminate" Then
    If WScript.Arguments.Count < 2 Then Fail "terminate: pid expected", 2
    pid = ParsePid(WScript.Arguments(1))
    Set items = svc.ExecQuery("SELECT ProcessId FROM Win32_Process WHERE ProcessId=" & pid)
    If Err.Number <> 0 Then Fail "terminate query: " & Err.Number & " " & Err.Description, 3
    count = 0
    For Each p In items
        count = count + 1
        WScript.Echo "FOUND=1"
        WScript.Echo "RC=" & p.Terminate()
        If Err.Number <> 0 Then Fail "terminate call: " & Err.Number & " " & Err.Description, 3
    Next
    If Err.Number <> 0 Then Fail "terminate enumerate: " & Err.Number & " " & Err.Description, 3
    If count = 0 Then
        WScript.Echo "FOUND=0"
        WScript.Echo "RC=-1"
    End If

Else
    Fail "unknown action: " & action, 2
End If

WScript.Echo "DONE"
WScript.Quit 0

Sub Fail(message, code)
    WScript.Echo "ERROR=" & message
    WScript.Quit code
End Sub

Function ParsePid(text)
    If Not IsNumeric(text) Then Fail "invalid pid: " & text, 2
    Err.Clear
    ParsePid = CLng(text)
    If Err.Number <> 0 Then Fail "invalid pid: " & text, 2
End Function

Function EscapeWql(text)
    EscapeWql = Replace(CStr(text), "'", "''")
End Function

Function SafeText(value)
    If IsNull(value) Or IsEmpty(value) Then
        SafeText = ""
    Else
        SafeText = CStr(value)
    End If
End Function

Function OneLine(value)
    Dim text
    text = SafeText(value)
    text = Replace(text, vbCrLf, " ")
    text = Replace(text, vbCr, " ")
    text = Replace(text, vbLf, " ")
    OneLine = text
End Function

Function Num(value)
    If IsNull(value) Or IsEmpty(value) Then
        Num = 0
    ElseIf Not IsNumeric(value) Then
        Num = 0
    Else
        Num = CDbl(value)
    End If
End Function
