# House Sitter for Hubitat

House Sitter gives an empty home the appearance of an evening routine. It visits the Hubitat rooms you choose in order, varies the transition times each day, and starts the lights or music you selected for each room.

## Install and configure

1. Assign your lighting devices to rooms in Hubitat. Use only switches and plugs that control lighting.
2. In **Apps Code**, choose **New App**, paste in the House Sitter source, and save. In **Automations**, choose **Add User App**, then **House Sitter**. [House Sitter source](../Hubitat/HouseSitter/app/HouseSitter.groovy)
3. Open **Rooms, lights, and music**. Choose the rooms, authorize the switches House Sitter can use, and select the individual lights in each room. Use **Move up** or **Move down** to order the rooms.
4. Open **Weekly hours**. Turn on the days you want and enter start and end times in the hub’s time zone. An end time earlier than the start time means the window ends the next day. For example, Friday 8:00 p.m. to 1:00 a.m. includes the first hour of Saturday.
5. To reuse hours, choose **Copy day**, select the source and one or more destinations, and review the listed days before choosing **Copy and replace selected days**. Copying an Off day also turns the selected days off.
6. Optionally choose a mode such as **Away**. Choose **Arm** when you want House Sitter to start using the schedule. With a mode selected, the app waits until the hub is in that mode. Choose **Disarm** to stop an active visit or edit the setup.

The main page shows the current room or when House Sitter is waiting. Enable **Log activity** to see visits and action requests in Hubitat Logs. Lights already on when a visit begins are left alone. An overlapping rule or manual control can still change a light while House Sitter is active.

## Add music to a room

Create two dedicated action-only rules in Rule Machine 5.x. Choose actions that can run immediately so playback and cleanup stay within the room visit. [Rule Machine API](https://docs2.hubitat.com/en/apps/rule-machine#rule-machine-api)

1. Name the first rule **Kitchen music start**. Set its actions to play the intended favorite, playlist, or routine using the existing speaker integration. For example, with Sonos Integrator, choose its custom favorite action on the kitchen player and select a saved favorite. A rule can target multiple speakers or a configured speaker group. [Sonos Integrator favorites](https://community.hubitat.com/t/new-sonos-integrator/165995)
2. Name the second rule **Kitchen music stop**. Set its actions to stop or pause playback on the same targets. Run each rule’s actions in Rule Machine and confirm the speaker responds.
3. In House Sitter, select both rules under Kitchen. Music starts partway into each visit. House Sitter requests the stop rule when the room visit ends, the schedule ends, you disarm, or the hub leaves the selected mode.

The two rules control the actual music source, volume, and behavior when a speaker is already playing. Use a dedicated playback target or add a guard to your music rules if someone else may be listening. Hubitat Logs show rule requests. The speaker integration determines when playback actually changes.

## Validation

```sh
python3 .agents/skills/_scripts/hub_lint.py Hubitat/HouseSitter/app/HouseSitter.groovy
groovy Hubitat/HouseSitter/tests/house_sitter_test.groovy
```

The offline harness uses a simulated hub clock, scheduler, switch devices, and Rule Machine. Use the manual procedure to verify live callback delivery and playback. [Live validation procedure](manual-validation.md#house-sitter-simulates-an-evening-and-stops-at-the-cutoff)
