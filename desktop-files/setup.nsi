; Matrix Files setup: asks which drive, then puts login.exe and upload.exe on it.
; Nothing is written to this computer, so it needs no admin rights and leaves no trace.
; Without a window (used by the build's own check): setup.exe /S /DRIVE=E:\
; Without a window (used by the build's own check): setup.exe /S /DRIVE=E: and a backslash
!include MUI2.nsh
!include nsDialogs.nsh
!include LogicLib.nsh
!include FileFunc.nsh
!insertmacro GetParameters
!insertmacro GetOptions

!define APP "src-tauri\target\release\matrix-files.exe"
Name "Matrix Files"
OutFile "out\setup.exe"
RequestExecutionLevel user
SetCompressor /SOLID lzma
BrandingText " "
!define MUI_ICON "src-tauri\icons\icon.ico"
!define MUI_ABORTWARNING
VIProductVersion "2.0.0.0"
VIAddVersionKey ProductName "Matrix Files"
VIAddVersionKey FileDescription "Matrix Files setup"
VIAddVersionKey FileVersion "2.0.0"
VIAddVersionKey LegalCopyright "Matrix Messenger"

Var Drive     ; the chosen drive, like E:\ and then E:
Var Combo
Var Note
Var Next
Var LoggedIn

!define MUI_WELCOMEPAGE_TITLE "Matrix Files"
!define MUI_WELCOMEPAGE_TEXT "Send files from your phone to a USB drive, wherever it is.$\r$\n$\r$\nPlug in your USB drive, then click Next to choose it. Everything goes on that drive and nothing stays on this computer."
!insertmacro MUI_PAGE_WELCOME
Page custom PickDrive PickedDrive
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_TITLE "Matrix Files is on your drive"
!define MUI_FINISHPAGE_TEXT "It's in the folder $INSTDIR.$\r$\n$\r$\nLog in once with login.exe, which then removes itself. After that, open upload.exe whenever you want to receive files."
!define MUI_FINISHPAGE_RUN
!define MUI_FINISHPAGE_RUN_TEXT "Open it now"
!define MUI_FINISHPAGE_RUN_FUNCTION OpenIt
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_LANGUAGE "English"

; Which drives can be used is the app's own decision: USB only, never C:.
Function ReadDrives
  InitPluginsDir
  ${IfNot} ${FileExists} "$PLUGINSDIR\app.exe"
    File "/oname=$PLUGINSDIR\app.exe" "${APP}"
  ${EndIf}
  Delete "$PLUGINSDIR\drives.txt"
  nsExec::Exec '"$PLUGINSDIR\app.exe" --drives "$PLUGINSDIR\drives.txt"'
  Pop $0
FunctionEnd

; In: $1 = a line of the list (path, name, free, total). Out: $2 = path, $3 = what to show
Function SplitLine
  StrCpy $4 0
  StrCpy $5 ""
  StrCpy $2 ""
  StrCpy $3 ""
  StrCpy $6 0
  ${Do}
    StrCpy $7 $1 1 $4
    ${If} $7 == ""
    ${OrIf} $7 == "$\r"
    ${OrIf} $7 == "$\n"
    ${OrIf} $7 == "|"
      ${If} $6 = 0
        StrCpy $2 $5
        StrCpy $3 $5
      ${ElseIf} $6 = 1
        ${If} $5 != ""
          StrCpy $3 "$3  $5"
        ${EndIf}
      ${ElseIf} $6 = 2
        StrCpy $3 "$3  ($5 free"
      ${Else}
        StrCpy $3 "$3 of $5)"
      ${EndIf}
      ${If} $7 != "|"
        ${ExitDo}
      ${EndIf}
      IntOp $6 $6 + 1
      StrCpy $5 ""
    ${Else}
      StrCpy $5 "$5$7"
    ${EndIf}
    IntOp $4 $4 + 1
  ${Loop}
FunctionEnd

Function FillDrives
  Call ReadDrives
  SendMessage $Combo ${CB_RESETCONTENT} 0 0
  StrCpy $8 0
  ClearErrors
  FileOpen $9 "$PLUGINSDIR\drives.txt" r
  ${IfNot} ${Errors}
    ${Do}
      ClearErrors
      FileReadUTF16LE $9 $1
      ${If} ${Errors}
        ${ExitDo}
      ${EndIf}
      Call SplitLine
      ${If} $2 != ""
        ${NSD_CB_AddString} $Combo $3
        IntOp $8 $8 + 1
      ${EndIf}
    ${Loop}
    FileClose $9
  ${EndIf}
  ${If} $8 = 0
    ${NSD_SetText} $Note "No USB drive found. Plug one in, then click Look again."
    EnableWindow $Next 0
  ${Else}
    SendMessage $Combo ${CB_SETCURSEL} 0 0
    ${NSD_SetText} $Note "Only USB drives are shown. Files already on the drive are left alone."
    EnableWindow $Next 1
  ${EndIf}
FunctionEnd
Function LookAgain
  Pop $0
  Call FillDrives
FunctionEnd

Function PickDrive
  !insertmacro MUI_HEADER_TEXT "Choose your drive" "Where should Matrix Files go?"
  nsDialogs::Create 1018
  Pop $0
  ${NSD_CreateLabel} 0 6u 100% 12u "USB drive:"
  Pop $0
  ${NSD_CreateDropList} 0 20u 70% 80u ""
  Pop $Combo
  ${NSD_CreateButton} 74% 19u 26% 15u "Look again"
  Pop $0
  ${NSD_OnClick} $0 LookAgain
  ${NSD_CreateLabel} 0 44u 100% 24u ""
  Pop $Note
  GetDlgItem $Next $HWNDPARENT 1
  Call FillDrives
  nsDialogs::Show
FunctionEnd

Function PickedDrive
  ${NSD_GetText} $Combo $0
  StrCpy $Drive $0 3
  Call CheckDrive
  ${If} $Drive == ""
    MessageBox MB_ICONEXCLAMATION "That drive isn't there any more. Choose it again."
    Call FillDrives
    Abort
  ${EndIf}
FunctionEnd

; Is $Drive still one that may be used? Empties it if not.
Function CheckDrive
  Call ReadDrives
  StrCpy $8 ""
  ClearErrors
  FileOpen $9 "$PLUGINSDIR\drives.txt" r
  ${IfNot} ${Errors}
    ${Do}
      ClearErrors
      FileReadUTF16LE $9 $1
      ${If} ${Errors}
        ${ExitDo}
      ${EndIf}
      Call SplitLine
      ${If} $2 != ""
      ${AndIf} $2 == $Drive
        StrCpy $8 $2
      ${EndIf}
    ${Loop}
    FileClose $9
  ${EndIf}
  StrCpy $Drive $8
FunctionEnd

Function .onInit
  ${If} ${Silent}
    ${GetParameters} $0
    ClearErrors
    ${GetOptions} $0 "/DRIVE=" $Drive
    Call CheckDrive
    ${If} $Drive == ""
      SetErrorLevel 3
      Quit
    ${EndIf}
  ${EndIf}
FunctionEnd

Section
  StrCpy $Drive $Drive 2 ; E:
  StrCpy $INSTDIR "$Drive\Matrix Files"
  SetOutPath "$INSTDIR"
  ; Already logged in from before: this is an update, so upload.exe is all it needs.
  StrCpy $LoggedIn 0
  ${If} ${FileExists} "$Drive\.matrix-files\config.json"
    StrCpy $LoggedIn 1
  ${EndIf}
  again:
  ClearErrors
  CopyFiles /SILENT "$PLUGINSDIR\app.exe" "$INSTDIR\upload.exe"
  ${If} $LoggedIn = 0
    CopyFiles /SILENT "$PLUGINSDIR\app.exe" "$INSTDIR\login.exe"
  ${EndIf}
  ${If} ${Errors}
    MessageBox MB_RETRYCANCEL|MB_ICONEXCLAMATION "Couldn't write to the drive. If Matrix Files is open, close it and try again." /SD IDCANCEL IDRETRY again
    SetErrorLevel 2
    Abort "Matrix Files wasn't installed."
  ${EndIf}
  ; The one-file version this replaces.
  Delete "$Drive\CLICK ME FOR UPLOADS.exe"
  SetOutPath "$TEMP" ; lets go of the drive
SectionEnd

Function OpenIt
  ${If} $LoggedIn = 1
    Exec '"$INSTDIR\upload.exe"'
  ${Else}
    Exec '"$INSTDIR\login.exe"'
  ${EndIf}
FunctionEnd
