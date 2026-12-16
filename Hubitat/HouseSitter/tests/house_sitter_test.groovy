import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class TestLight {
    long id
    long roomId
    String displayName
    String switchValue = "off"
    List<String> commands = []
    boolean failOn

    String currentValue(String attribute) { switchValue }

    void on() {
        if (failOn) throw new IllegalStateException("Offline")
        commands << "on"
        switchValue = "on"
    }

    void off() {
        commands << "off"
        switchValue = "off"
    }
}

class TestLocation {
    TimeZone timeZone = TimeZone.getTimeZone("America/Chicago")
    List modes = [[id: 11L, name: "Away"], [id: 12L, name: "Home"]]
    Map currentMode = modes[0]
}

class TestHub {
    Map settings = [:]
    Map state = [:]
    Map job
    List subscriptions = []
    List warnings = []
    List ui = []
    List rooms = [[id: 1L, name: "Kitchen", deviceIds: [101L, 102L, 103L]], [id: 2L, name: "Den", deviceIds: [201L]]]
    List lights = [
        new TestLight(id: 101, roomId: 1, displayName: "Counter"),
        new TestLight(id: 102, roomId: 1, displayName: "Table", switchValue: "on"),
        new TestLight(id: 103, roomId: 1, displayName: "Lamp"),
        new TestLight(id: 201, roomId: 2, displayName: "Reading lamp")
    ]
    TestLocation location = new TestLocation()
    long clock = Instant.parse("2026-12-15T23:50:00Z").toEpochMilli()

    Binding bind() {
        return new Binding([
            app: [id: 37L, label: "House Sitter", getRooms: { rooms },
                  updateSetting: { String key, Map data -> settings[key] = data.value },
                  removeSetting: { String key -> settings.remove(key) }],
            location: location,
            settings: settings,
            state: state,
            now: { clock },
            log: [debug: { }, info: { }, warn: { warnings << it.toString() }],
            subscribe: { target, String attribute, String handler -> subscriptions << [target, attribute, handler] },
            unsubscribe: { subscriptions.clear() },
            runOnce: { Date date, String handler, Map opts ->
                assert date.time > clock
                assert opts.overwrite
                job = [time: date.time, handler: handler, data: opts.data]
            },
            unschedule: { String handler -> if (job?.handler == handler) job = null },
            definition: { Map definition -> assert definition.menu == "Automations" },
            preferences: { Closure content -> content() },
            page: { Map -> },
            dynamicPage: { Map page, Closure content -> ui.clear(); content(); return page },
            section: { Object[] args -> if (args.size() > 1) ui << args[0].toString(); args[-1]() },
            href: { Map link -> ui << link },
            paragraph: { String message -> ui << message },
            input: { Map field -> ui << field }
        ])
    }

    void executeNext(Script app) {
        Map next = job
        job = null
        clock = next.time
        app.invokeMethod(next.handler, next.data)
    }

    void setClock(String iso) { clock = Instant.parse(iso).toEpochMilli() }
}

GroovyClassLoader loader = new GroovyClassLoader(getClass().classLoader)
Class rm = loader.parseClass('''
    package hubitat.helper
    class RMUtils {
        static def rules
        static List calls
        static def getRuleList(String version) {
            assert version == "5.0"
            return rules
        }
        static void sendAction(List ids, String action, String label, String version) {
            assert action == "runRuleAct" && label == "House Sitter" && version == "5.0"
            calls << ids
        }
    }
''', "RMUtils.groovy")
Class appType = loader.parseClass(new File("Hubitat/HouseSitter/app/HouseSitter.groovy"))
int scenarios = 0
def test = { String title, Closure exercise ->
    TestHub hub = new TestHub()
    Script script = appType.newInstance()
    script.binding = hub.bind()
    rm.rules = [31: "Play Kitchen Favorite", 32: "Stop Kitchen Music"]
    rm.calls = []
    script.run()
    exercise(hub, script)
    scenarios++
    println("PASS ${title}")
}

def setDay = { Map settings, int day, String start, String end ->
    settings["enabled_${day}"] = true
    settings["start_${day}"] = start
    settings["end_${day}"] = end
}

def setup = { TestHub hub, Script script ->
    setDay(hub.settings, 1, "18:00", "22:00")
    hub.settings.putAll([selectedRooms: ["1", "2"], authorizedLights: hub.lights,
                        lights_1: ["101", "102"], lights_2: ["201"],
                        musicStart_1: "31", musicStop_1: "32", allowedMode: "11"])
    script.installed()
    script.appButtonHandler("up_1")
}

test("empty install and startup stay disarmed") { hub, script ->
    script.hubStartupHandler()
    script.installed()
    assert !hub.job && !hub.subscriptions
    script.mainPage()
    assert hub.ui.contains("Disarmed")
    script.appButtonHandler("arm")
    assert hub.state.armMessage.contains("Enable at least one day")
    assert !hub.state.configuration
    script.schedulePage()
    assert hub.ui.findAll { it instanceof Map && it.type == "bool" }.size() == 7
}

test("room UI scopes switches and supports explicit ordering") { hub, script ->
    setup(hub, script)
    script.roomsPage()
    assert hub.ui.indexOf("1. Kitchen") < hub.ui.indexOf("2. Den")
    assert hub.ui.find { it instanceof Map && it.name == "lights_1" }.options ==
        [["101": "Counter"], ["102": "Table"], ["103": "Lamp"]]
    assert hub.ui.find { it instanceof Map && it.name == "lights_2" }.options == [["201": "Reading lamp"]]
    assert hub.ui.find { it instanceof Map && it.name == "musicStart_1" }.options.first() == ["31": "Play Kitchen Favorite"]
    script.appButtonHandler("down_1")
    script.roomsPage()
    assert hub.ui.indexOf("1. Den") < hub.ui.indexOf("2. Kitchen")
}

test("copy previews and applies selected day replacements, including Off") { hub, script ->
    setDay(hub.settings, 0, "2026-01-01T00:00:00.000-0600", "09:30")
    setDay(hub.settings, 2, "17:00", "21:00")
    hub.settings.putAll([copySource: "0", copyDestinations: ["0", "2", "3"]])
    script.copyDayPage()
    assert hub.ui.any { it instanceof String && it.contains("Monday (00:00 to 09:30)") }
    assert hub.ui.contains("Wednesday (17:00 to 21:00)")
    script.appButtonHandler("applyCopy")
    assert hub.settings.enabled_2 && hub.settings.enabled_3
    assert hub.settings.start_2 == hub.settings.start_3 && hub.settings.end_2 == "09:30"
    hub.settings.copySource = "1"
    hub.settings.copyDestinations = ["2", "3"]
    script.appButtonHandler("applyCopy")
    assert hub.settings.enabled_2 == false && hub.settings.enabled_3 == false
    assert !hub.settings.containsKey("start_2") && !hub.settings.containsKey("end_3")
    assert hub.settings.enabled_0
}

test("copy rejects overlap across Sunday and Monday without any writes") { hub, script ->
    setDay(hub.settings, 0, "00:00", "02:00")
    setDay(hub.settings, 2, "22:00", "01:00")
    hub.settings.putAll([copySource: "2", copyDestinations: ["3", "6"]])
    Map before = new LinkedHashMap(hub.settings)
    script.appButtonHandler("applyCopy")
    assert hub.state.copyMessage.contains("Monday and Sunday overlap")
    assert hub.settings == before
    assert script.validateWeek(["0": [enabled: true, start: "07:00", end: "07:00"]]).errors
    assert script.validateWeek(["0": [enabled: true, start: "07:00"]]).errors
    assert !script.validateWeek(["6": [enabled: true, start: "22:00", end: "01:00"],
                                "0": [enabled: true, start: "01:00", end: "02:00"]]).errors
}

test("overnight and daylight-saving boundaries use the hub’s wall clock") { hub, script ->
    ZoneId zone = hub.location.timeZone.toZoneId()
    def instant = { String iso -> Instant.parse(iso).toEpochMilli() }
    Map overnight = ["6": [start: 1320, end: 60]]
    Map found = script.currentAndNextWindow(overnight, instant("2026-12-14T06:30:00Z"), zone)
    assert found.current == [start: instant("2026-12-14T04:00:00Z"), end: instant("2026-12-14T07:00:00Z")]
    assert !script.currentAndNextWindow(overnight, found.current.end, zone).current
    assert script.boundary(LocalDate.parse("2026-03-08"), 140, zone) == instant("2026-03-08T08:00:00Z")
    assert script.boundary(LocalDate.parse("2026-11-01"), 75, zone) == instant("2026-11-01T06:15:00Z")
    Map skipped = script.currentAndNextWindow(["6": [start: 140, end: 160]], instant("2026-03-08T07:59:00Z"), zone)
    assert !skipped.current && skipped.next.start > instant("2026-03-09T00:00:00Z")
}

test("daily room timing varies and stays ordered, staggered, and inside the window") { hub, script ->
    List rooms = [[name: "Kitchen", lights: ["101", "102"]], [name: "Den", lights: ["201"]]]
    long start = hub.clock
    long length = 14400000L
    List first = script.buildVisits([start: start, end: start + length], rooms, 37L)
    List next = script.buildVisits([start: start + 86400000L, end: start + 86400000L + length], rooms, 37L)
    assert first*.room*.name == ["Kitchen", "Den"]
    assert first[0].start >= start && first[0].end == first[1].start && first[1].end == start + length
    assert first[0].lights[0].at < first[0].lights[1].at && first[0].lights[1].at < first[0].musicAt
    assert first[0].end - start != next[0].end - start - 86400000L
    assert first == script.buildVisits([start: start, end: start + length], rooms, 37L)
}

test("one scheduler advances the room sequence and cleans up only its starts") { hub, script ->
    setup(hub, script)
    script.appButtonHandler("arm")
    assert hub.state.configuration.rooms*.id == ["1", "2"]
    assert hub.subscriptions*.last() == ["modeChanged"]
    assert hub.job.handler == "scheduledWake"
    hub.executeNext(script) // Window opens.
    while (!hub.state.visit) hub.executeNext(script)
    assert hub.lights[0].commands == ["on"]
    assert hub.lights[1].commands.empty && hub.lights[2].commands.empty && hub.lights[3].commands.empty
    script.mainPage()
    assert hub.ui.contains("Running in Kitchen")
    while (rm.calls.empty) hub.executeNext(script)
    assert rm.calls == [["31"]]
    while (hub.state.visit.roomName == "Kitchen") hub.executeNext(script)
    assert hub.lights[0].commands == ["on", "off"] && hub.lights[1].commands.empty
    assert hub.lights[3].commands == ["on"]
    assert rm.calls == [["31"], ["32"]]
    hub.executeNext(script) // Hard cutoff.
    assert hub.lights[3].commands == ["on", "off"]
    assert !hub.state.visit && hub.job.time > hub.clock
}

test("mode exit, disarm, and stale callbacks cannot leave pending starts") { hub, script ->
    setup(hub, script)
    hub.location.currentMode = hub.location.modes[1]
    hub.setClock("2026-12-16T00:45:00Z")
    script.appButtonHandler("arm")
    assert !hub.job && hub.lights.every { it.commands.empty }
    hub.location.currentMode = hub.location.modes[0]
    script.modeChanged(null)
    assert hub.lights[0].commands == ["on"] && rm.calls == [["31"]]
    Map stale = hub.job.data
    hub.location.currentMode = hub.location.modes[1]
    script.modeChanged(null)
    assert hub.lights[0].commands == ["on", "off"] && rm.calls == [["31"], ["32"]]
    assert !hub.job && !hub.state.visit && hub.state.configuration
    script.scheduledWake(stale)
    assert !hub.job
    hub.location.currentMode = hub.location.modes[0]
    script.modeChanged(null)
    assert hub.state.visit
    stale = hub.job.data
    script.appButtonHandler("disarm")
    script.scheduledWake(stale)
    assert !hub.job && !hub.state.visit && !hub.state.configuration && !hub.subscriptions
    assert hub.lights[0].commands == ["on", "off", "on", "off"]
    assert rm.calls == [["31"], ["32"], ["31"], ["32"]]
}

test("music-only rooms require a valid pair and can run without a mode restriction") { hub, script ->
    setDay(hub.settings, 1, "18:00", "22:00")
    rm.rules = [["31": "Play Kitchen Favorite"], ["32": "Stop Kitchen Music"]]
    hub.settings.putAll([selectedRooms: ["1"], musicStart_1: "31"])
    hub.setClock("2026-12-16T02:00:00Z")
    script.appButtonHandler("arm")
    assert hub.state.armMessage.contains("two distinct, available music rules") && !hub.job
    hub.settings.musicStop_1 = "32"
    script.appButtonHandler("arm")
    assert rm.calls == [["31"]] && hub.subscriptions.empty && hub.state.visit
    script.uninstalled()
    assert rm.calls == [["31"], ["32"]] && !hub.job && !hub.state.visit
}

test("restart survives JSON state and skips elapsed visits") { hub, script ->
    setup(hub, script)
    hub.setClock("2026-12-16T00:45:00Z")
    script.appButtonHandler("arm")
    Map roundTrip = new JsonSlurper().parseText(JsonOutput.toJson(hub.state))
    hub.state.clear()
    hub.state.putAll(roundTrip)
    hub.job = null
    script.hubStartupHandler()
    assert hub.lights[0].commands == ["on"] && rm.calls == [["31"]]
    assert hub.job && hub.state.visit.roomName == "Kitchen"
    hub.setClock("2026-12-16T03:00:00Z")
    script.hubStartupHandler()
    assert hub.state.visit.roomName == "Den" && hub.lights[3].commands == ["on"]
    assert hub.lights[0].commands == ["on", "off"] && rm.calls == [["31"], ["32"]]
}

test("a late wake beyond cutoff sends cleanup only, even with failed and removed devices") { hub, script ->
    setup(hub, script)
    hub.lights[0].failOn = true
    hub.settings.lights_1 = ["101", "102", "103"]
    hub.setClock("2026-12-16T00:45:00Z")
    script.appButtonHandler("arm")
    assert hub.lights[0].commands.empty && hub.lights[2].commands == ["on"]
    assert hub.warnings.any { it.contains("Unable to turn on light 101") }
    hub.setClock("2026-12-16T04:05:00Z")
    rm.rules = []
    script.scheduledWake(hub.job.data)
    assert hub.lights[2].commands == ["on", "off"] && hub.lights[3].commands.empty
    assert hub.warnings.any { it.contains("music stop rule") } && !hub.state.visit
}

println("${scenarios} House Sitter scenarios passed.")
