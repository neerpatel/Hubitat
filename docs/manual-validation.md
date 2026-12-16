# Manual validation

## House Sitter simulates an evening and stops at the cutoff

1. Install House Sitter on an authorized test hub. Use two rooms with test lights or virtual switches. Set one selected light to On before starting and leave one authorized light unselected. Use a test speaker and dedicated Rule Machine start and stop actions for one room.
2. Configure both rooms and move one above the other. Set today’s hours to begin soon and run for at least eight minutes. Copy the hours to two inactive dates in the weekly editor and verify the preview and saved hours. Set the optional mode to a test mode you can safely enter and leave.
3. Arm in a different mode. Confirm the app shows it is waiting and test devices do not change. Enter the selected mode during the window. Confirm the app shows the expected room, selected lights turn on in sequence, and music actually plays. Compare the light events and rule requests with Hubitat Logs.
4. Leave the selected mode with a visit active. Confirm the app sends Off to the lights it started, requests the music stop rule, and cancels pending starts. Confirm the pre-existing On light stays on and the unselected light receives no commands. Re-enter the mode and verify the app proceeds with the current visit. Repeat with **Disarm** and confirm it stays disarmed across later mode changes.
5. Arm for a second short window and let it end naturally. Confirm all app-started lights and music stop, no new start occurs after cutoff, and the next window is shown. On a test hub where a reboot is authorized, reboot during a visit and confirm any elapsed visit is skipped and previously started actions in the current visit are not duplicated.
6. Disarm, remove the test app instance and dedicated rules, and restore the original mode and test device states. Record the firmware, device drivers, and relevant event and log timestamps with the observed results.
