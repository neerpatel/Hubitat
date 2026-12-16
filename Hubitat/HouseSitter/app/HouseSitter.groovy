import groovy.transform.Field
import hubitat.helper.RMUtils
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

@Field static final List<String> DAYS = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"].asImmutable()
@Field static final int DAY_MINUTES = 1440
@Field static final String RULE_MACHINE_VERSION = "5.0"

String appVersion() { return "0.1.0" }

definition(
    name: "House Sitter",
    namespace: "neerpatel/house-sitter",
    author: "Neer Patel",
    description: "Simulate an evening with selected lights and music while you are away.",
    version: appVersion(),
    menu: "Automations",
    iconUrl: "",
    iconX2Url: "",
    installOnOpen: true,
    singleInstance: true,
    singleThreaded: true
)

preferences {
    page(name: "mainPage")
    page(name: "roomsPage")
    page(name: "schedulePage")
    page(name: "copyDayPage")
}

def mainPage() {
    return dynamicPage(name: "mainPage", title: "House Sitter", install: true, uninstall: true) {
        section("Status") {
            paragraph(html(statusText()))
            if (state.armMessage) paragraph(html(state.armMessage))
            if (state.configuration) {
                input name: "disarm", type: "button", title: "Disarm"
                paragraph("Disarm House Sitter to edit the setup.")
            } else {
                input name: "arm", type: "button", title: "Arm"
            }
        }
        if (!state.configuration) {
            section("Setup") {
                href(name: "roomsLink", page: "roomsPage", title: "Rooms, lights, and music")
                href(name: "scheduleLink", page: "schedulePage", title: "Weekly hours")
                List modes = (location.getModes() ?: []).collect { [(it.id.toString()): it.name.toString()] }
                input name: "allowedMode", type: "enum", title: "Only run in this mode (optional)", options: modes
                input name: "txtEnable", type: "bool", title: "Log activity", defaultValue: true
                input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: false
            }
        }
    }
}

def roomsPage() {
    return dynamicPage(name: "roomsPage", title: "Rooms, lights, and music") {
        if (state.configuration) {
            section { paragraph("Disarm House Sitter to edit rooms and devices.") }
            return
        }

        Map rooms = hubRooms()
        List order = roomOrder(rooms)
        Map lights = authorizedLights()
        List rules = order ? ruleOptions() : []
        section("Choose rooms and authorize lights") {
            if (!rooms) paragraph("Add rooms in Hubitat before setting up House Sitter.")
            input name: "selectedRooms", type: "enum", title: "Rooms to use", options: rooms.collect { id, room -> [(id): room.name] },
                multiple: true, submitOnChange: true
            input name: "authorizedLights", type: "capability.switch", title: "Lights and lamp switches House Sitter can use",
                multiple: true, showFilter: true, submitOnChange: true
        }
        order.eachWithIndex { String id, int index ->
            Map room = rooms[id]
            List lightOptions = room.deviceIds.findAll { lights.containsKey(it) }
                .collect { [(it): lights[it].displayName.toString()] }
            section(html("${index + 1}. ${room.name}")) {
                if (lightOptions) {
                    input name: "lights_${id}", type: "enum", title: "Lights to use", options: lightOptions, multiple: true
                } else {
                    paragraph("Authorize a light assigned to this room to use it here.")
                }
                if (rules) {
                    input name: "musicStart_${id}", type: "enum", title: "Start music rule (optional)", options: rules
                    input name: "musicStop_${id}", type: "enum", title: "Stop music rule (optional)", options: rules
                } else {
                    paragraph("Add start and stop actions in Rule Machine to set up music.")
                }
                if (index > 0) input name: "up_${id}", type: "button", title: "Move up"
                if (index < order.size() - 1) input name: "down_${id}", type: "button", title: "Move down"
            }
        }
    }
}

def schedulePage() {
    return dynamicPage(name: "schedulePage", title: "Weekly hours") {
        if (state.configuration) {
            section { paragraph("Disarm House Sitter to edit weekly hours.") }
            return
        }

        Map result = validateWeek(readWeek())
        section {
            paragraph("Times use the hub’s time zone. An end time earlier than the start time ends the next day.")
            result.errors.each { paragraph(html(it)) }
            href(name: "copyLink", page: "copyDayPage", title: "Copy day")
        }
        DAYS.eachWithIndex { String day, int index ->
            String key = index.toString()
            section(day) {
                input name: "enabled_${key}", type: "bool", title: "On", defaultValue: false, submitOnChange: true
                if (settings["enabled_${key}"] == true) {
                    input name: "start_${key}", type: "time", title: "Start", submitOnChange: true
                    input name: "end_${key}", type: "time", title: "End", submitOnChange: true
                }
            }
        }
    }
}

def copyDayPage() {
    return dynamicPage(name: "copyDayPage", title: "Copy day") {
        section {
            if (state.configuration) {
                paragraph("Disarm House Sitter to copy weekly hours.")
                return
            }

            List options = DAYS.withIndex().collect { day, index -> [(index.toString()): day] }
            String source = settings.copySource?.toString()
            List targets = copyTargets(source)
            input name: "copySource", type: "enum", title: "Copy from", options: options, submitOnChange: true
            input name: "copyDestinations", type: "enum", title: "Copy to", options: options.findAll { !it.containsKey(source) },
                multiple: true, submitOnChange: true
            if (options.any { it.containsKey(source) } && targets) {
                Map week = readWeek()
                paragraph(html("${DAYS[source.toInteger()]} (${describeDay(week[source])}) will replace these days:"))
                targets.each { String id -> paragraph(html("${DAYS[id.toInteger()]} (${describeDay(week[id])})")) }
                input name: "applyCopy", type: "button", title: "Copy and replace selected days"
            }
            if (state.copyMessage) paragraph(html(state.copyMessage))
        }
    }
}

private String html(Object value) {
    return value.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

private List<String> ids(Object selected) {
    if (selected == null) return []
    return (selected instanceof Collection ? selected : [selected]).collect { it?.toString() }.findAll { it }.unique()
}

private Map hubRooms() {
    List rooms = (app.getRooms() ?: []).sort { it.name?.toLowerCase() }
    return rooms.collectEntries { [it.id.toString(), [name: it.name.toString(), deviceIds: ids(it.deviceIds)]] }
}

private List<String> roomOrder(Map rooms) {
    List selected = ids(settings.selectedRooms)
    List previous = state.roomOrder ?: []
    return (previous + rooms.keySet().toList()).unique().findAll { selected.contains(it) && rooms.containsKey(it) }
}

private Map authorizedLights() {
    return (settings.authorizedLights ?: []).findAll { it != null }.collectEntries { [it.id.toString(), it] }
}

private List<Map> ruleOptions() {
    try {
        def rules = RMUtils.getRuleList(RULE_MACHINE_VERSION)
        List entries = rules instanceof Map ? [rules] : (rules ?: [])
        return entries.findAll { it instanceof Map }.collectMany { Map entry ->
            entry.collect { key, name -> [(key.toString()): name.toString()] }
        }
    } catch (Exception ignored) {
        log.warn("Unable to list Rule Machine actions.")
        return []
    }
}

private boolean hasRule(List<Map> options, String id) {
    return options.any { it.keySet().any { key -> key.toString() == id } }
}

private Map readWeek() {
    return (0..<DAYS.size()).collectEntries { int day ->
        [day.toString(), [enabled: settings["enabled_${day}"] == true, start: settings["start_${day}"], end: settings["end_${day}"]]]
    }
}

private Integer clockMinutes(Object value) {
    // Keep the wall-clock hour and minute. The date and offset belong to the time picker, not the weekly window.
    def time = value?.toString() =~ /^(?:\d{4}-\d{2}-\d{2}T)?([01]\d|2[0-3]):([0-5]\d)(?::|$)/
    return time.find() ? time.group(1).toInteger() * 60 + time.group(2).toInteger() : null
}

private Map validateWeek(Map week) {
    int weekMinutes = DAYS.size() * DAY_MINUTES
    List errors = []
    Map windows = [:]
    List intervals = []
    DAYS.eachWithIndex { String name, int index ->
        String id = index.toString()
        Map day = week[id]
        if (!day?.enabled) return

        Integer start = clockMinutes(day.start)
        Integer end = clockMinutes(day.end)
        if (start == null || end == null || start == end) {
            errors << "${name} needs two different times.".toString()
            return
        }

        windows[id] = [start: start, end: end]
        int weekStart = index * DAY_MINUTES + start
        int weekEnd = index * DAY_MINUTES + end + (end < start ? DAY_MINUTES : 0)
        intervals << [start: weekStart, end: Math.min(weekEnd, weekMinutes), name: name]
        if (weekEnd > weekMinutes) intervals << [start: 0, end: weekEnd - weekMinutes, name: name]
    }

    intervals.sort { it.start }
    intervals.eachWithIndex { Map interval, int index ->
        if (index > 0 && intervals[index - 1].end > interval.start) {
            errors << "${intervals[index - 1].name} and ${interval.name} overlap.".toString()
        }
    }
    return [windows: windows, errors: errors]
}

private String describeDay(Map day) {
    if (!day.enabled) return "Off"
    Integer start = clockMinutes(day.start)
    Integer end = clockMinutes(day.end)
    if (start == null || end == null) return "Incomplete hours"
    return "${formatClock(start)} to ${formatClock(end)}${end < start ? ' the next day' : ''}"
}

private String formatClock(int minutes) {
    return String.format("%02d:%02d", minutes.intdiv(60), minutes % 60)
}

private List<String> copyTargets(String source) {
    return ids(settings.copyDestinations).findAll { it != source && it ==~ /[0-6]/ }
}

private void copyDay() {
    String source = settings.copySource?.toString()
    List<String> targets = copyTargets(source)
    Map week = readWeek()
    Map day = week[source]
    if (day == null || !targets) return

    targets.each { week[it] = day }
    List errors = validateWeek(week).errors
    if (errors) {
        state.copyMessage = "Copy would leave invalid hours. ${errors.join(' ')}".toString()
        return
    }

    targets.each { String id ->
        app.updateSetting("enabled_${id}".toString(), [type: "bool", value: day.enabled])
        ["start", "end"].each { String field ->
            String name = "${field}_${id}"
            if (day[field]) app.updateSetting(name, [type: "time", value: day[field]])
            else app.removeSetting(name)
        }
    }
    state.copyMessage = "Copied ${DAYS[source.toInteger()]} to ${targets.collect { DAYS[it.toInteger()] }.join(', ')}.".toString()
}

private Map validatedConfiguration() {
    Map week = validateWeek(readWeek())
    List errors = week.errors
    if (!week.windows && !errors) errors << "Enable at least one day in Weekly hours."
    if (!location.timeZone) errors << "Set the hub’s time zone before arming."

    Map rooms = hubRooms()
    Map lights = authorizedLights()
    List roomIds = roomOrder(rooms)
    List rules = []
    if (roomIds.any { settings["musicStart_${it}"] || settings["musicStop_${it}"] }) rules = ruleOptions()
    List activities = roomIds.collect { String id ->
        Map room = rooms[id]
        List lightIds = ids(settings["lights_${id}"]).findAll { room.deviceIds.contains(it) && lights.containsKey(it) }
        String startRule = settings["musicStart_${id}"]?.toString()
        String stopRule = settings["musicStop_${id}"]?.toString()
        if ((startRule || stopRule) && (!startRule || !stopRule || startRule == stopRule || !hasRule(rules, startRule) || !hasRule(rules, stopRule))) {
            errors << "${room.name} needs two distinct, available music rules.".toString()
        }
        if (!lightIds && !startRule) errors << "Choose lights or music for ${room.name}, or remove the room.".toString()
        return [id: id, name: room.name, lights: lightIds, startRule: startRule, stopRule: stopRule]
    }
    if (!activities) errors << "Choose at least one room and its lights or music."
    return [errors: errors, windows: week.windows, rooms: activities, mode: ids(settings.allowedMode).find()]
}

private long boundary(LocalDate date, int minutes, ZoneId zone) {
    LocalDateTime local = date.atStartOfDay().plusMinutes(minutes)
    def transition = zone.rules.getTransition(local)
    // Move missing spring times to the first valid time and use the first occurrence of repeated fall times.
    return (transition?.isGap() ? transition.instant : local.atZone(zone).toInstant()).toEpochMilli()
}

private Map currentAndNextWindow(Map windows, long at, ZoneId zone) {
    LocalDate today = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    Map result = [:]
    for (int offset = -1; offset <= 7; offset++) {
        LocalDate date = today.plusDays(offset)
        Map hours = windows[(date.dayOfWeek.value - 1).toString()]
        if (!hours) continue

        long start = boundary(date, hours.start, zone)
        LocalDate endDate = hours.end < hours.start ? date.plusDays(1) : date
        long end = boundary(endDate, hours.end, zone)
        if (end <= start || end <= at) continue

        Map window = [start: start, end: end]
        if (start <= at) {
            result.current = window
        } else {
            result.next = window
            break
        }
    }
    return result
}

private List buildVisits(Map window, List rooms, long appId) {
    long duration = window.end - window.start
    long slice = duration.intdiv(rooms.size())
    Random random = new Random(window.start ^ appId)
    int jitterLimit = Math.min(600000L, slice.intdiv(5)).intValue()
    long start = window.start + random.nextInt(Math.min(300000L, slice.intdiv(10)).intValue() + 1)
    return rooms.withIndex().collect { Map room, int index ->
        long end = window.end
        if (index < rooms.size() - 1) {
            end = window.start + (index + 1) * slice + random.nextInt(2 * jitterLimit + 1) - jitterLimit
        }
        long span = end - start
        long stagger = Math.min(60000L, span.intdiv(10))
        List lights = room.lights.withIndex().collect { String id, int position ->
            [id: id, at: start + (position * stagger).intdiv(Math.max(1, room.lights.size() - 1))]
        }
        Map visit = [room: room, start: start, end: end, lights: lights, musicAt: start + span.intdiv(4)]
        start = end
        return visit
    }
}

private String statusText() {
    Map config = state.configuration
    if (!config) return "Disarmed"
    if (!location.timeZone) return "Waiting for the hub’s time zone to be set."

    ZoneId zone = location.timeZone.toZoneId()
    Map windows = currentAndNextWindow(config.windows, now(), zone)
    if (!modeAllows(config)) {
        String detail = windows.current ? " The current window is open." : nextWindowText(windows.next, zone)
        return "Waiting for the selected hub mode.${detail}"
    }
    if (state.visit && now() < state.visit.end) return "Running in ${state.visit.roomName}"
    if (windows.current) return "Waiting for the next room visit."
    return "Waiting for scheduled hours.${nextWindowText(windows.next, zone)}"
}

private String nextWindowText(Map window, ZoneId zone) {
    if (!window) return ""
    def start = Instant.ofEpochMilli(window.start).atZone(zone)
    return " Next window starts ${DAYS[start.dayOfWeek.value - 1]} at ${formatClock(start.hour * 60 + start.minute)}."
}

private boolean modeAllows(Map config) {
    return !config.mode || config.mode == location.currentMode?.id?.toString()
}

private void activity(String message) {
    if (settings.txtEnable != false) log.info(message)
}

private void reschedule(Long time) {
    int generation = (state.wakeGeneration ?: 0) + 1
    state.wakeGeneration = generation
    if (time == null) {
        unschedule("scheduledWake")
        return
    }
    if (settings.logEnable) log.debug("Scheduling the next transition for ${new Date(time)}.")
    long at = now()
    runOnce(new Date(time > at ? time : at + 1000L), "scheduledWake", [overwrite: true, misfire: "ignore", data: [generation: generation]])
}

private boolean runMusicRule(String id, String action, String roomName, Map startingVisit = null) {
    try {
        if (hasRule(ruleOptions(), id)) {
            if (startingVisit && !canStart(state.configuration, startingVisit)) return false
            RMUtils.sendAction([id], "runRuleAct", app.label, RULE_MACHINE_VERSION)
            activity("Requested music ${action} in ${roomName}.")
            return true
        }
        log.warn("The music ${action} rule in ${roomName} is unavailable.")
    } catch (Exception ignored) {
        log.warn("The music ${action} rule in ${roomName} could not be requested.")
    }
    return false
}

private void finishVisit() {
    Map visit = state.visit
    if (!visit) return

    Map lights = authorizedLights()
    if (visit.musicStarted) runMusicRule(visit.stopRule, "stop", visit.roomName)
    visit.startedLights.each { String id ->
        def light = lights[id]
        try {
            if (light == null) log.warn("Light ${id} in ${visit.roomName} is unavailable for cleanup.")
            else light.off()
        } catch (Exception ignored) {
            log.warn("Unable to turn off light ${id} in ${visit.roomName}.")
        }
    }
    state.remove("visit")
    activity("Finished House Sitter visit in ${visit.roomName}.")
}

private boolean canStart(Map config, Map visit) {
    return state.configuration && modeAllows(config) && now() < visit.end
}

private void runVisit(Map config, Map visit, long at) {
    Map room = visit.room
    Map running = state.visit
    if (!running) {
        running = [start: visit.start, end: visit.end, roomName: room.name, stopRule: room.stopRule,
                   attemptedLights: [], startedLights: [], musicAttempted: false, musicStarted: false]
        activity("Started House Sitter visit in ${room.name}.")
    }

    Map lights = authorizedLights()
    visit.lights.each { Map action ->
        if (action.at > at || running.attemptedLights.contains(action.id) || !canStart(config, visit)) return

        running.attemptedLights << action.id
        def light = lights[action.id]
        try {
            if (light?.getRoomId()?.toString() != room.id) {
                log.warn("Light ${action.id} is unavailable in ${room.name}.")
            } else {
                String current = light.currentValue("switch")
                if (current == "off" && canStart(config, visit)) {
                    light.on()
                    running.startedLights << action.id
                    activity("Requested light ${action.id} on in ${room.name}.")
                } else if (!(current in ["on", "off"])) {
                    log.warn("Light ${action.id} in ${room.name} did not report an on or off state.")
                }
            }
        } catch (Exception ignored) {
            log.warn("Unable to turn on light ${action.id} in ${room.name}.")
        }
    }

    if (room.startRule && !running.musicAttempted && visit.musicAt <= at && canStart(config, visit)) {
        running.musicAttempted = true
        running.musicStarted = runMusicRule(room.startRule, "start", room.name, visit)
    }
    state.visit = running
}

private void reconcile() {
    Map config = state.configuration
    if (!config || !location.timeZone || !modeAllows(config)) {
        finishVisit()
        reschedule(null)
        return
    }

    long at = now()
    Map windows = currentAndNextWindow(config.windows, at, location.timeZone.toZoneId())
    List visits = windows.current ? buildVisits(windows.current, config.rooms, app.id as long) : []
    Map visit = visits.find { it.start <= at && at < it.end }
    if (state.visit && (!visit || state.visit.start != visit.start)) finishVisit()

    if (visit) {
        runVisit(config, visit, at)
        List<Long> pending = [visit.end]
        pending.addAll(visit.lights.findAll { it.at > at }.collect { it.at })
        if (visit.room.startRule && visit.musicAt > at) pending << visit.musicAt
        reschedule(pending.min())
    } else {
        Map nextVisit = visits.find { it.start > at }
        reschedule((nextVisit?.start ?: windows.next?.start) as Long)
    }
}

void appButtonHandler(String button) {
    if (button == "disarm") {
        state.remove("configuration")
        state.remove("armMessage")
        updated()
        activity("House Sitter disarmed.")
        return
    }
    if (state.configuration) return

    if (button == "arm") {
        Map config = validatedConfiguration()
        if (config.errors) {
            state.armMessage = config.errors.join(" ")
            return
        }
        state.remove("armMessage")
        state.configuration = config.findAll { key, value -> key != "errors" }
        activity("House Sitter armed.")
        updated()
    } else if (button == "applyCopy") {
        copyDay()
    } else if (button.startsWith("up_") || button.startsWith("down_")) {
        List order = roomOrder(hubRooms())
        int current = order.indexOf(button.substring(button.indexOf("_") + 1))
        int destination = current + (button.startsWith("up_") ? -1 : 1)
        if (current >= 0 && destination >= 0 && destination < order.size()) {
            Collections.swap(order, current, destination)
            state.roomOrder = order
        }
    }
}

void scheduledWake(Map data) {
    if (data?.generation == state.wakeGeneration) reconcile()
}

void modeChanged(evt) { reconcile() }

void hubStartupHandler() { updated() }

void installed() { updated() }

void updated() {
    unsubscribe()
    if (state.configuration?.mode) subscribe(location, "mode", "modeChanged")
    reconcile()
}

void uninstalled() {
    state.remove("configuration")
    reconcile()
}
