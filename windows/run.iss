// Relayarr's Setup: running a command while the wizard can still be moved (included by relayarr.iss, and by
// test-run.iss, which checks it). Inno's Exec with ewWaitUntilTerminated disables the wizard while it waits, and Windows
// won't let a disabled window be dragged. Run starts the command itself (CreateProcessW, hidden and in the program's
// own folder, as Exec starts it) and waits on the process, handling the window's messages meanwhile, so nothing goes through cmd: no script to be
// read in the wrong code page, no quotes for cmd to drop around a path with & or brackets, no AutoRun.
// Only for an x64 Setup: the records below are laid out as 64-bit Windows has them.

type
  { MSG: 48 bytes, never read here, only handed back. }
  TMsg = record
    A, B, C, D, E, F: Int64;
  end;
  { STARTUPINFOW: 104 bytes, all zero but its size (cb, the first 4 bytes) and its flags (dwFlags, the top 4 bytes of
    G), STARTF_USESHOWWINDOW, so that wShowWindow (the low 2 bytes of H, 0) is SW_HIDE, as Exec's SW_HIDE. }
  TStartupInfo = record
    Cb, A, B, C, D, E, F, G, H, I, J, K, L: Int64;
  end;
  { PROCESS_INFORMATION: the process's and its thread's handles, then their ids. }
  TProcessInfo = record
    Process, Thread, Ids: Int64;
  end;

const
  PM_REMOVE = 1;
  CREATE_NO_WINDOW = $08000000;
  { STARTF_USESHOWWINDOW (1) in dwFlags, the top half of TStartupInfo.G. }
  USE_SHOW_WINDOW = 4294967296;
  WAIT_TIMEOUT = 258;

function PeekMessage(var lpMsg: TMsg; hWnd: HWND; wMsgFilterMin, wMsgFilterMax, wRemoveMsg: Cardinal): Boolean;
  external 'PeekMessageW@user32.dll stdcall';
function TranslateMessage(var lpMsg: TMsg): Boolean;
  external 'TranslateMessage@user32.dll stdcall';
function DispatchMessage(var lpMsg: TMsg): Int64;
  external 'DispatchMessageW@user32.dll stdcall';
{ The pointers Run never passes (no application name apart from the command line, no security attributes or
  environment of its own) are 0, as Int64. }
function CreateProcess(lpApplicationName: Int64; lpCommandLine: String; lpProcessAttributes, lpThreadAttributes: Int64;
  bInheritHandles: Boolean; dwCreationFlags: Cardinal; lpEnvironment: Int64; lpCurrentDirectory: String;
  var lpStartupInfo: TStartupInfo; var lpProcessInformation: TProcessInfo): Boolean;
  external 'CreateProcessW@kernel32.dll stdcall';
function WaitForSingleObject(hHandle: Int64; dwMilliseconds: Cardinal): Cardinal;
  external 'WaitForSingleObject@kernel32.dll stdcall';
function GetExitCodeProcess(hProcess: Int64; var lpExitCode: Cardinal): Boolean;
  external 'GetExitCodeProcess@kernel32.dll stdcall';
function CloseHandle(hObject: Int64): Boolean;
  external 'CloseHandle@kernel32.dll stdcall';

function GetCurrentProcessId: Cardinal;
  external 'GetCurrentProcessId@kernel32.dll stdcall';

procedure HandleMessages;
var
  Msg: TMsg;
begin
  while PeekMessage(Msg, 0, 0, 0, PM_REMOVE) do
  begin
    TranslateMessage(Msg);
    DispatchMessage(Msg);
  end;
end;

{ Waits about Ms milliseconds, handling the window's messages all the while. }
procedure Pause(Ms: Integer);
var
  I: Integer;
begin
  for I := 1 to Ms div 25 do
  begin
    HandleMessages;
    Sleep(25);
  end;
end;

{ Runs Exe with Params without a window, logging how it ended, and gives its exit code (-1 if it couldn't be started),
  with Setup's wizard enabled and answering all the while. Like Exec, it waits as long as the command runs. }
function Run(const Exe, Params: String): Integer;
var
  Startup: TStartupInfo;
  Info: TProcessInfo;
  Code: Cardinal;
begin
  Result := -1;
  Startup.Cb := 104;
  Startup.G := USE_SHOW_WINDOW;
  if CreateProcess(0, '"' + Exe + '" ' + Params, 0, 0, False, CREATE_NO_WINDOW, 0, ExtractFileDir(Exe), Startup, Info) then
  begin
    CloseHandle(Info.Thread);
    while WaitForSingleObject(Info.Process, 25) = WAIT_TIMEOUT do
      HandleMessages;
    if GetExitCodeProcess(Info.Process, Code) then
      Result := Code;
    CloseHandle(Info.Process);
  end;
  Log(Format('%s %s: %d', [Exe, Params, Result]));
end;
