; WireLess's own steps in the installer that Tauri builds. The names of the four macros are Tauri's.

; Never restart by itself: on the last page "later" is the choice already made.
!define MUI_FINISHPAGE_REBOOTLATER_DEFAULT

!define WL_DRIVER "USBip-0.9.8.1-x64.exe"
!define WL_DRIVER_VERSION "0.9.8.1"
; Where the driver's own installer notes the version it installed.
!define WL_DRIVER_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\{199505b0-b93d-4521-a8c7-897818e0205a}_is1"
!define WL_BEFORE "USB devices, including mouse and keyboard, may stop for a few seconds. Save your work and stop copying to USB drives first. The PC has to restart afterwards."

; Asks a running WireLess, installed or not, to let go of its devices and stop.
!macro WL_QUIT
  ${If} ${FileExists} "$INSTDIR\wireless-app.exe"
    ExecWait '"$INSTDIR\wireless-app.exe" --quit'
  ${EndIf}
!macroend

!macro WL_DRIVER_VERSION_TO _OUT
  SetRegView 64
  ClearErrors
  ReadRegStr ${_OUT} HKLM "${WL_DRIVER_KEY}" "DisplayVersion"
  SetRegView lastused
!macroend

; The same mark the app writes: a key Windows removes by itself at the next restart.
; HKEY_LOCAL_MACHINE, REG_OPTION_VOLATILE, KEY_WRITE in the 64-bit view.
!macro WL_MARK_RESTART
  System::Call 'advapi32::RegCreateKeyExW(p 0x80000002, w "Software\WireLess-RestartNeeded", i 0, p 0, i 1, i 0x20106, p 0, *p .r2, p 0) i .r3'
  ${If} $3 = 0
    System::Call 'advapi32::RegCloseKey(p r2)'
  ${EndIf}
!macroend

!macro NSIS_HOOK_PREINSTALL
  !insertmacro WL_QUIT
!macroend

!macro NSIS_HOOK_POSTINSTALL
  ; A copy run from some other folder, which would keep the installed one from starting.
  !insertmacro WL_QUIT

  !insertmacro WL_DRIVER_VERSION_TO $0
  ${If} $0 != "${WL_DRIVER_VERSION}"
    ; A silent install gets the "no" answers: the driver is never changed without a yes.
    ${If} $0 == ""
      MessageBox MB_YESNO|MB_ICONQUESTION "WireLess needs the free usbip-win2 USB driver (${WL_DRIVER_VERSION}) to connect the TV's devices.$\r$\n$\r$\nInstall it now?$\r$\n$\r$\n${WL_BEFORE}" /SD IDNO IDNO wl_driver_done
    ${Else}
      MessageBox MB_YESNO|MB_ICONQUESTION|MB_DEFBUTTON2 "This PC has USB driver version $0, and WireLess needs ${WL_DRIVER_VERSION}. Other programs may use the one you have.$\r$\n$\r$\nReplace it?$\r$\n$\r$\n${WL_BEFORE}" /SD IDNO IDNO wl_driver_done
    ${EndIf}

    DetailPrint "Installing the USB driver..."
    ClearErrors
    ExecWait '"$INSTDIR\driver\${WL_DRIVER}" /SILENT /SUPPRESSMSGBOXES /NORESTART /TYPE=compact /TASKS=vcredist /LOG="$INSTDIR\driver\driver-setup.log"' $1
    ${IfNot} ${Errors}
    ${AndIf} $1 = 0
      !insertmacro WL_DRIVER_VERSION_TO $0
    ${Else}
      StrCpy $0 ""
    ${EndIf}

    ${If} $0 == "${WL_DRIVER_VERSION}"
      !insertmacro WL_MARK_RESTART
      SetRebootFlag true
      ; The last page then only asks about the restart, so its desktop shortcut box is not shown.
      Call CreateOrUpdateDesktopShortcut
    ${Else}
      MessageBox MB_OK|MB_ICONEXCLAMATION "The USB driver was not installed. WireLess is installed, and you can try again from inside it.$\r$\n$\r$\nThe driver's log: $INSTDIR\driver\driver-setup.log" /SD IDOK
    ${EndIf}
  wl_driver_done:
  ${EndIf}
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  !insertmacro WL_QUIT
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  Delete "$INSTDIR\driver\driver-setup.log"
  RMDir "$INSTDIR\driver"
  RMDir "$INSTDIR"
  ; "Delete the application data" was ticked. Our own files by name, never the whole folder.
  ${If} $DeleteAppDataCheckboxState = 1
  ${AndIf} $UpdateMode <> 1
    SetShellVarContext current
    Delete "$LOCALAPPDATA\WireLess\config*.json"
    Delete "$LOCALAPPDATA\WireLess\config*.tmp"
    Delete "$LOCALAPPDATA\WireLess\wireless.log"
    Delete "$LOCALAPPDATA\WireLess\wireless.old.log"
    Delete "$LOCALAPPDATA\WireLess\driver-setup.log"
    RMDir "$LOCALAPPDATA\WireLess"
  ${EndIf}
  ; The driver stays: other programs may use it.
  MessageBox MB_OK|MB_ICONINFORMATION "The USB driver (USBip) was left on this PC, as other programs may use it. You can remove it in Windows Settings, under Installed apps." /SD IDOK
!macroend
