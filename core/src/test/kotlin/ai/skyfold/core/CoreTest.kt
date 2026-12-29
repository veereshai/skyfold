package ai.skyfold.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActionParserTest {
    @Test fun parsesHarnessExample() {
        val out = """<think>Tony's email is visible.</think>
            <summary>Open Tony's email.</summary>
            <tool_call>{"action_type":"click","coordinate":[500,411]}</tool_call>"""
        val step = ActionParser.parse(out)
        assertEquals("Open Tony's email.", step.summary)
        assertEquals(Action.Click(NormPoint(500.0, 411.0)), step.action)
    }

    @Test fun ignoresToolCallInsideThinking() {
        val out = "I could <tool_call>{\"action_type\":\"wait\"}</tool_call></think>" +
            "<summary></summary><tool_call>{\"action_type\":\"navigate_back\"}</tool_call>"
        assertEquals(Action.NavigateBack, ActionParser.parse(out).action)
    }

    @Test fun readsAnAnswerWhileItIsWritten() {
        fun partial(s: String) = ActionParser.partialAnswer("<summary>x</summary>\n<tool_call>$s")
        assertNull(partial("""{"action_type":"cl"""))
        assertNull(partial("""{"action_type":"answer","text":""""))
        assertEquals("Tokyo is", partial("""{"action_type":"answer","text":"Tokyo is"""))
        assertEquals("say \"hi\"\n1", partial("""{"action_type":"answer","text":"say \"hi\"\n1"}"""))
        assertEquals("caf", partial("""{"action_type":"answer","text":"caf\u00e"""))
        assertEquals("half", partial("""{"action_type":"answer","text":"half\"""))
    }

    @Test fun parsesEveryActionType() {
        fun a(json: String) = ActionParser.parse("<tool_call>$json</tool_call>").action
        assertIs<Action.DoubleTap>(a("""{"action_type":"double_tap","coordinate":[1,2]}"""))
        assertIs<Action.LongPress>(a("""{"action_type":"long_press","coordinate":[1,2]}"""))
        assertEquals(
            Action.Drag(NormPoint(200.0, 300.0), NormPoint(800.0, 700.0)),
            a("""{"action_type":"drag","start_coordinate":[200,300],"end_coordinate":[800,700]}"""),
        )
        assertEquals(Action.InputText("Hello"), a("""{"action_type":"input_text","text":"Hello"}"""))
        assertEquals(Action.Answer("25"), a("""{"action_type":"answer","text":"25"}"""))
        assertEquals(Action.Scroll(ScrollDirection.UP), a("""{"action_type":"scroll","direction":"up"}"""))
        assertEquals(Action.Status(true), a("""{"action_type":"status","goal_status":"complete"}"""))
        assertEquals(Action.Status(false), a("""{"action_type":"status","goal_status":"infeasible"}"""))
        assertEquals(Action.NavigateHome, a("""{"action_type":"navigate_home"}"""))
        assertEquals(Action.Wait, a("""{"action_type":"wait"}"""))
        assertEquals(Action.KeyboardEnter, a("""{"action_type":"keyboard_enter"}"""))
    }

    @Test fun rejectsBadOutput() {
        assertFailsWith<ActionParseException> { ActionParser.parse("no call here") }
        assertFailsWith<ActionParseException> { ActionParser.parse("<tool_call>{\"action_type\":\"fly\"}</tool_call>") }
        assertFailsWith<ActionParseException> { ActionParser.parse("<tool_call>not json</tool_call>") }
    }

    @Test fun scalesCoordinates() {
        assertEquals(Pair(1080f, 1170f), NormPoint(500.0, 500.0).toPixels(2160, 2340))
        assertEquals(Pair(2160f, 0f), NormPoint(1200.0, -5.0).toPixels(2160, 2340))
    }
}

class PromptsTest {
    @Test fun systemPromptMatchesHarnessTemplate() {
        val expected = javaClass.getResource("/system_prompt.txt")!!.readText()
        assertEquals(expected, Prompts.SYSTEM)
    }

    @Test fun userPromptMatchesHarnessLayout() {
        assertEquals("Task:\nTASK\n\nHistory:\n1. a\n2. b", Prompts.user("TASK", listOf("a", "b")))
        assertEquals("Task:\nTASK\n\nHistory:", Prompts.user("TASK", emptyList()))
    }
}

class CommandRouterTest {
    @Test fun routesSimpleCommandsWithoutTheModel() {
        assertEquals(Route.Stop, CommandRouter.route("Stop!"))
        assertEquals(Route.Stop, CommandRouter.route("cancel that"))
        assertEquals(Route.Back, CommandRouter.route("go back"))
        assertEquals(Route.Home, CommandRouter.route("Go home."))
        assertEquals(Route.Scroll(ScrollDirection.UP), CommandRouter.route("scroll up"))
        assertEquals(Route.Scroll(ScrollDirection.DOWN), CommandRouter.route("scroll"))
        assertEquals(Route.OpenApp("google maps", null), CommandRouter.route("Open Google Maps"))
        assertEquals(Route.Tap("search"), CommandRouter.route("tap on the search"))
        assertEquals(Route.Type("Hello, world!"), CommandRouter.route("type Hello, world!"))
        assertEquals(Route.Search("cheap ramen"), CommandRouter.route("search for cheap ramen"))
    }

    @Test fun endsTheConversation() {
        for (c in listOf("Stop.", "stop listening", "Bye", "That's all.")) assertEquals(Route.Stop, CommandRouter.route(c), c)
    }

    @Test fun splitsOpenAndTheRest() {
        assertEquals(
            Route.OpenApp("uber eats", "find the cheapest ramen"),
            CommandRouter.route("open Uber Eats and find the cheapest ramen"),
        )
        assertEquals(Route.OpenApp("maps", "navigate to Reston"), CommandRouter.route("Open Maps and then navigate to Reston."))
        assertEquals(Route.OpenApp("maps", "navigate to Reston"), CommandRouter.route("open maps, then navigate to Reston"))
    }

    @Test fun routesNavigationToMaps() {
        assertEquals(Route.Navigate("Reston", true), CommandRouter.route("navigate to Reston"))
        assertEquals(Route.Navigate("12 Main St, Reston", true), CommandRouter.route("Take me to 12 Main St, Reston."))
        assertEquals(Route.Navigate("Dulles Airport", false), CommandRouter.route("give me directions to Dulles Airport in Google Maps"))
        assertEquals(Route.Navigate("Bed Bath and Beyond", true), CommandRouter.route("navigate to Bed Bath and Beyond"))
        assertEquals(Route.Back, CommandRouter.route("navigate back"))
        assertIs<Route.Model>(CommandRouter.route("navigate to Reston and find a coffee shop"))
    }

    @Test fun routesEverythingInTheOriginalVideo() {
        val expected = mapOf(
            "What Android version is this?" to Route.Fact(FactKind.ANDROID_VERSION),
            "Search Google Maps for Indian restaurants near me." to Route.MapsSearch("Indian restaurants near me"),
            "Open the first one." to Route.PickItem(1),
            "Show me the photos." to Route.Show("photos"),
            "Next." to Route.Next,
            "Back." to Route.Back,
            "Show me the menu." to Route.Show("menu"),
            "Which dish do you recommend?" to Route.AskScreen("Which dish do you recommend?"),
            "Show me the screen timeout setting." to Route.Locate("screen timeout", open = true),
            "Where is NFC?" to Route.Locate("NFC", open = false),
            "Open the clock up and show me the world clock." to Route.OpenApp("the clock", "show me the world clock"),
            "Post on X saying testing skydive from my fold." to Route.PostOnX("testing skydive from my fold."),
            "What is the capital of Japan?" to Route.Ask("What is the capital of Japan?"),
        )
        for ((said, route) in expected) assertEquals(route, CommandRouter.route(said), said)
    }

    @Test fun onlyGeneralQuestionsSkipTheScreen() {
        for (q in listOf("Who wrote Dune?", "how many ounces are in a pound", "What's the boiling point of water")) assertIs<Route.Ask>(CommandRouter.route(q), q)
        for (q in listOf("what's the weather", "who sent me that message", "when is my next alarm", "which of my apps are open")) {
            assertIs<Route.Model>(CommandRouter.route(q), q)
        }
        for (q in listOf("how much is the cheapest ramen", "what does this say", "recommend a dish")) assertIs<Route.AskScreen>(CommandRouter.route(q), q)
    }

    @Test fun keepsNearbyPhrasesApart() {
        assertEquals(Route.Search("ramen"), CommandRouter.route("search for ramen"))
        assertEquals(Route.OpenApp("youtube", "search for cat videos"), CommandRouter.route("search YouTube for cat videos"))
        assertEquals(Route.MapsSearch("coffee"), CommandRouter.route("find coffee on Google Maps"))
        assertEquals(Route.Fact(FactKind.STORAGE), CommandRouter.route("tell me how much storage is free"))
        assertEquals(Route.Fact(FactKind.BATTERY), CommandRouter.route("find the battery percentage"))
        assertEquals(Route.Fact(FactKind.TIME), CommandRouter.route("What's the time?"))
        assertIs<Route.Model>(CommandRouter.route("how much storage does WhatsApp use"))
        assertIs<Route.Model>(CommandRouter.route("what is the battery life of a Galaxy S26"))
        assertIs<Route.Model>(CommandRouter.route("post the photo to my story"))
        assertEquals(Route.OpenApp("settings", null), CommandRouter.route("open settings"))
        assertEquals(Route.Navigate("Reston", start = true), CommandRouter.route("navigate to Reston"))
    }

    @Test fun looksUpPlacesNearbyInMaps() {
        val places = mapOf(
            "Show me restaurants nearby." to "restaurants nearby",
            "find me a coffee shop near me" to "coffee shop near me",
            "Where's the nearest gas station?" to "nearest gas station",
            "where is the closest pharmacy" to "closest pharmacy",
            "are there any parks around here" to "parks around here",
            "Indian restaurants near me" to "Indian restaurants near me",
            "search for ramen close by" to "ramen close by",
        )
        for ((said, query) in places) assertEquals(Route.MapsSearch(query), CommandRouter.route(said), said)
        val others = listOf(
            "find restaurants near me and call the first one", "show me bluetooth devices nearby", "find the nearest sushi on Yelp",
            "order pizza near me", "call a taxi near me", "text Sam that I'm nearby", "open Yelp and find ramen near me", "Where is NFC?",
            "Show me the photos.", "what's the weather near me", "find my friends nearby",
        )
        for (said in others) assertTrue(CommandRouter.route(said) !is Route.MapsSearch, said)
    }

    @Test fun searchesInMapsWithoutTheModel() {
        assertEquals(Route.MapsSearch("coffee"), CommandRouter.routeIn("Maps", "search for coffee"))
        assertEquals(Route.Search("cats"), CommandRouter.routeIn("YouTube", "search for cats"))
        assertEquals(Route.Navigate("Reston", start = true), CommandRouter.routeIn("Maps", "navigate to Reston"))
    }

    @Test fun ignoresLongTalkButNotDictation() {
        val talk = "so I was telling her that we should probably leave a bit earlier because the traffic on the bridge has been terrible " +
            "all week and nobody wants to sit there again"
        assertTrue(CommandRouter.isOverheard(talk) && CommandRouter.isOverheard("what $talk"))
        assertTrue(!CommandRouter.isOverheard("type $talk") && !CommandRouter.isOverheard("Post on X saying $talk"))
        assertTrue(!CommandRouter.isOverheard("open Uber Eats and find the cheapest ramen that can be here before seven tonight"))
    }

    @Test fun understandsPoliteRequests() {
        val expected = mapOf(
            "Can you open Maps?" to Route.OpenApp("maps", null),
            "Could you please show me the photos" to Route.Show("photos"),
            "Hey, can you show me restaurants nearby please?" to Route.MapsSearch("restaurants nearby"),
            "I want you to go back" to Route.Back,
            "Would you navigate to Reston for me?" to Route.Navigate("Reston", start = true),
            "can you stop" to Route.Stop,
            "You search for audio file" to Route.Search("audio file"), // the first word is easily missed
            "Can you recommend a dish?" to Route.AskScreen("recommend a dish?"),
            "Type can you call me please." to Route.Type("can you call me please."),
            "Can you go to sleep mode and text Sam" to Route.OpenApp("sleep mode", "text Sam"),
            "Can you call my brother?" to Route.Model("Can you call my brother"),
            "Can your phone do this" to Route.Model("Can your phone do this"),
        )
        for ((said, route) in expected) assertEquals(route, CommandRouter.route(said), said)
    }

    @Test fun noticesUnfinishedSentences() {
        for (said in listOf("Can you post", "Post.", "open", "navigate to", "Show me the", "search for", "Where is", "open maps and", "Take me to my", "post on X saying")) {
            assertTrue(CommandRouter.isUnfinished(said), said)
        }
        for (said in listOf(
            "Next", "back", "stop", "open Maps", "turn it on", "where is NFC", "what is this for", "Which dish do you recommend?", "send", "play", "scroll down",
            "what's on plan A", "show me the menu", "Post hello on Facebook", "show me what this is for", "find a place to eat at",
        )) assertTrue(!CommandRouter.isUnfinished(said), said)
        assertEquals("Can you post hello from my fold", CommandRouter.continued("Can you post", "hello from my fold"))
        assertEquals("open Maps", CommandRouter.continued("Can you post", "open Maps"))
        assertTrue(CommandRouter.isFiller("Okay.") && CommandRouter.isFiller("Can you") && !CommandRouter.isFiller("next"))
    }

    @Test fun sendsQuestionsToTheModel() {
        val r = CommandRouter.route("what's the cheapest ramen on this menu?")
        assertEquals(Route.AskScreen("what's the cheapest ramen on this menu?"), r)
        assertTrue(CommandRouter.isPart("photos") && !CommandRouter.isPart("my photos") && !CommandRouter.isPart("calendar"))
    }
}

class MatcherTest {
    private val apps = listOf(
        InstalledApp("WhatsApp", "com.whatsapp"),
        InstalledApp("Maps", "com.google.android.apps.maps"),
        InstalledApp("Camera", "com.sec.android.app.camera"),
        InstalledApp("Gallery", "com.sec.android.gallery3d"),
        InstalledApp("Google Photos", "com.google.android.apps.photos"),
    )

    @Test fun matchesAppNames() {
        assertEquals("com.whatsapp", AppMatcher.best("whats app", apps)?.packageName)
        assertEquals("com.sec.android.app.camera", AppMatcher.best("the camera", apps)?.packageName)
        assertEquals("com.google.android.apps.photos", AppMatcher.best("photos", apps)?.packageName)
        assertNull(AppMatcher.best("spotify", apps))
        assertEquals("com.whatsapp", AppMatcher.exact("whats app", apps)?.packageName)
        assertNull(AppMatcher.exact("photos", apps))
    }

    private fun node(text: String, clickable: Boolean = true, editable: Boolean = false, top: Int = 0) =
        ScreenNode(text, null, null, null, Bounds(0, top, 100, top + 50), clickable, editable, false)

    @Test fun findsNodesBySpokenLabel() {
        val nodes = listOf(node("Search"), node("Settings"), node("Sign in"))
        assertEquals("Settings", NodeMatcher.find("settings", nodes)?.text)
        assertEquals("Sign in", NodeMatcher.find("sign in", nodes)?.text)
        assertNull(NodeMatcher.find("checkout", nodes))
    }

    @Test fun picksTheNthResultNotTheChipsInside() {
        fun box(l: Int, t: Int, r: Int, b: Int, text: String? = null, scroll: Boolean = false) =
            ScreenNode(text, null, null, null, Bounds(l, t, r, b), !scroll, false, scroll)
        val nodes = listOf(
            box(0, 200, 900, 1900, scroll = true),
            box(0, 210, 300, 280, "Open now"), box(0, 205, 900, 290, "Search here"),
            box(20, 300, 880, 900), box(40, 320, 600, 380, "Oorja Indian Dining"), box(40, 780, 300, 860, "Directions"),
            box(20, 920, 880, 1500), box(40, 940, 600, 1000, "The India"),
        )
        assertEquals(Bounds(20, 300, 880, 900), NodeMatcher.item(1, nodes, 2160, 1972)?.bounds)
        assertEquals(Bounds(20, 920, 880, 1500), NodeMatcher.item(2, nodes, 2160, 1972)?.bounds)
        assertNull(NodeMatcher.item(3, nodes, 2160, 1972))
        val name = node("Oorja", clickable = false).copy(bounds = Bounds(40, 700, 600, 760))
        assertEquals("Oorja", NodeMatcher.title(nodes[3], nodes + name).text) // not "Directions", which is a button
        assertEquals(Bounds(20, 300, 880, 900), NodeMatcher.row(name, nodes + name))
        assertEquals("Photo 1 of 20", NodeMatcher.findClearly("photos", listOf(node("Photo 1 of 20"), node("Reviews")))?.text)
        assertNull(NodeMatcher.findClearly("photos", listOf(node("Reviews"))))
    }

    /** The Maps results page on the Fold: a scrolling page with a heading, and the list inside it. */
    private val results = run {
        fun box(l: Int, t: Int, r: Int, b: Int, text: String? = null, click: Boolean = false, scroll: Boolean = false, type: String? = null, id: String? = null) =
            ScreenNode(text, null, id?.let { "com.google.android.apps.maps:id/$it" }, type, Bounds(l, t, r, b), click, false, scroll)
        listOf(
            box(-7, 1, 1240, 1971, click = true), box(-7, 1, 1240, 1971, scroll = true, type = "android.widget.ScrollView"),
            box(-7, 726, 1062, 884, click = true), box(-7, 783, 787, 873, "Indian restaurants near me"),
            box(-7, 884, 1240, 1971, scroll = true, id = "search_list_layout"), box(-7, 884, 1240, 1010, scroll = true), box(459, 884, 714, 1010, "Open now", click = true),
            box(-7, 1010, 1240, 1971, click = true), box(45, 1031, 1187, 1078, "Sponsored, About this ad"), box(224, 1031, 271, 1078, "About this ad", click = true),
            box(45, 1089, 966, 1153, "Curry House"), box(45, 1153, 255, 1209, "4.6 stars"),
            box(-7, 1286, 1240, 1638, click = true, scroll = true, type = "android.widget.HorizontalScrollView"),
            box(45, 1659, 1187, 1880, "American, Greek, Indian & More", click = true), box(969, 1775, 1123, 1831, "Visit Site Visit Site"),
            box(45, 1913, 371, 1971, "Directions", click = true), box(623, 1913, 909, 1971, "Website", click = true),
        )
    }

    @Test fun aHeadingIsNotTheFirstResult() {
        val nodes = results
        val first = NodeMatcher.item(1, nodes, 1247, 1970)
        assertEquals(Bounds(-7, 1010, 1240, 1971), first?.bounds)
        assertEquals("Curry House", NodeMatcher.title(first!!, nodes).text)
        assertNull(NodeMatcher.item(2, nodes, 1247, 1970))
    }

    @Test fun anAdvertIsNotWhatWasAskedFor() {
        fun could(target: String, x: Float, y: Float) = NodeMatcher.couldBe(target, x, y, results, 1247, 1970)
        assertFalse(could("purple elephant", 472f, 1750f))
        assertTrue(could("greek", 472f, 1750f) && could("directions", 200f, 1940f))
        assertTrue(could("the gear icon", 200f, 1940f)) // icons are often called something else
        fun check(command: String, x: Float, y: Float) = SafetyPolicy.checkWebsite(command, results.buttonText(x, y))
        assertIs<Verdict.Confirm>(check("open the first one", 472f, 1750f)) // the advert
        assertIs<Verdict.Confirm>(check("open the first one", 700f, 1940f)) // the Website button
        assertEquals(Verdict.Allow, check("open the first one", 500f, 1120f)) // the card, though both are inside it
        assertEquals(Verdict.Allow, check("tap website", 700f, 1940f))
    }

    /** Samsung's Connections page on the Fold, which leaves out the Airplane mode and Ultra-wideband rows. */
    private val connections = buildList {
        fun add(l: Int, t: Int, r: Int, b: Int, text: String? = null, click: Boolean = false, scroll: Boolean = false, check: Boolean = false) =
            add(ScreenNode(text, null, null, null, Bounds(l, t, r, b), click, false, scroll, check))
        add(-5, 278, 1241, 1971, scroll = true)
        add(20, 594, 1215, 731, click = true); add(67, 630, 299, 695, "Bluetooth"); add(1038, 594, 1157, 731, "Bluetooth", click = true, check = true)
        add(20, 731, 1215, 868, click = true); add(67, 767, 756, 832, "NFC and contactless payments"); add(1038, 731, 1157, 868, "NFC and contactless payments", click = true, check = true)
        add(20, 1057, 1215, 1167, "Identify the precise location of nearby")
        add(20, 1356, 1215, 1493, click = true); add(67, 1392, 376, 1457, "SIM manager")
    }

    @Test fun neverTapsWhatSettingsHides() {
        assertTrue(connections.isUnreadable(1097f, 1261f, 1246, 1970))
        assertFalse(connections.isUnreadable(300f, 1420f, 1246, 1970))
        assertTrue(SafetyPolicy.couldBeSwitch("com.android.settings", "Open it."))
        assertTrue(SafetyPolicy.couldBeSwitch("com.example", "Airplane mode is visible as a switch. Tap it."))
        assertFalse(SafetyPolicy.couldBeSwitch("com.google.android.apps.maps", "Switch to the photos of this place."))
        assertFalse(SafetyPolicy.mayFlipSwitches("show me the airplane mode setting"))
        assertEquals(true, SettingsMap.find("airplane mode")?.unreadable)
    }

    @Test fun circlesTheRowBetweenItsNeighbours() {
        fun spot(target: String, x: Float, y: Float) = NodeMatcher.spot(target, x, y, connections, 1246, 1970)
        assertEquals(Bounds(20, 1190, 1215, 1333), spot("Airplane mode", 1097f, 1261f))
        assertEquals(Bounds(20, 594, 1215, 731), spot("Bluetooth", 300f, 660f))
        assertNull(spot("Airplane mode", 300f, 1420f)) // that's SIM manager
    }

    @Test fun notificationsStayClosedUnlessAskedFor() {
        assertTrue(SafetyPolicy.opensPanel("show me the menu", 10f, 900f, 1970))
        assertFalse(SafetyPolicy.opensPanel("show me my notifications", 10f, 900f, 1970))
        assertFalse(SafetyPolicy.opensPanel("show me the menu", 900f, 200f, 1970))
    }

    /** The Photos tab of a place in Maps on the Fold. */
    @Test fun nextOnAGridOpensTheFirstPhoto() {
        fun box(l: Int, t: Int, r: Int, b: Int, id: String? = null, text: String? = null, click: Boolean = false, scroll: Boolean = false) =
            ScreenNode(text, null, id?.let { "com.google.android.apps.maps:id/$it" }, null, Bounds(l, t, r, b), click, false, scroll)
        fun thumbnail(n: Int, l: Int, t: Int, r: Int, b: Int) =
            listOf(box(l, t, r, b, "photo_gallery_photo_thumbnail", click = true), box(l, t, r, b, text = "Thumbnail #$n"))
        val grid = listOf(box(-5, 425, 1241, 1773, "photo_gallery_recyclerview_id", scroll = true), box(-5, 425, 1241, 927, "collection_sets_carousel", scroll = true)) +
            thumbnail(1, 4, 1098, 612, 1627) + thumbnail(3, 4, 1637, 612, 1773) + thumbnail(2, 622, 1098, 1231, 1773)
        assertEquals("Thumbnail #1", NodeMatcher.firstPhoto(grid, 1246, 1970)?.text)
        assertEquals("Thumbnail #2", NodeMatcher.firstPhoto(grid + box(20, 1560, 90, 1600, text = "0:30"), 1246, 1970)?.text)
        assertNull(NodeMatcher.firstPhoto(grid + box(0, 0, 1248, 1972, "lightbox_view_pager", scroll = true), 1246, 1970)) // one is open
        assertNull(NodeMatcher.firstPhoto(results, 1247, 1970))
    }

    /** On the Photos tab in Maps, "Menu" is both a tab and a category of photos. */
    @Test fun aTabWinsFromSomethingBelowItWithTheSameName() {
        fun box(l: Int, t: Int, r: Int, b: Int, text: String? = null, description: String? = null, click: Boolean = false) =
            ScreenNode(text, description, null, null, Bounds(l, t, r, b), click, false, false)
        val nodes = listOf(
            box(670, 425, 975, 927, description = "Menu", click = true), box(706, 741, 939, 875, "Menu"),
            box(151, 289, 339, 425, click = true), box(193, 326, 296, 388, "Menu", "Menu"),
        )
        assertEquals(326, NodeMatcher.findClearly("menu", nodes)?.bounds?.top)
        assertEquals("Menu", nodes[3].label)
    }

    @Test fun aRowThatFlipsAsAWholeIsASwitch() {
        val row = ScreenNode(null, null, null, null, Bounds(0, 0, 1000, 140), true, false, false)
        val switch = ScreenNode("Dark mode", null, null, null, Bounds(850, 40, 950, 100), false, false, false, checkable = true)
        assertTrue(listOf(row, switch).isSwitch(200f, 70f))
        assertFalse(listOf(row).isSwitch(200f, 70f))
    }

    @Test fun knowsWhereSettingsAre() {
        assertEquals("Connections", SettingsMap.find("NFC")?.section)
        assertEquals("Display", SettingsMap.find("screen timeout")?.section)
        assertEquals(false, SettingsMap.find("airplane mode")?.page) // a switch: point at it, never tap it
        assertNull(SettingsMap.find("Reston"))
    }

    @Test fun searchNeverPicksAChatBox() {
        val chat = node("Message", editable = true, top = 100)
        assertEquals("Search here", NodeMatcher.searchBox(listOf(chat, node("Search here", editable = true, top = 400)))?.text)
        assertEquals("Search", NodeMatcher.searchBox(listOf(chat, node("Search")))?.text)
        assertNull(NodeMatcher.searchBox(listOf(chat)))
    }

    @Test fun readsTheButtonEvenWhenTheTapIsOnItsEdge() {
        val page = ScreenNode("Software update", null, null, null, Bounds(0, 0, 1000, 1000), false, false, true)
        val box = ScreenNode(null, null, null, null, Bounds(100, 400, 900, 500), true, false, false)
        val text = ScreenNode("Check for updates", null, null, null, Bounds(400, 430, 600, 470), false, false, false)
        val nodes = listOf(page, box, text)
        assertEquals("Check for updates", nodes.tapLabel(500f, 450f))
        assertEquals("Check for updates", nodes.tapLabel(150f, 410f))
        assertEquals("Software update", nodes.tapLabel(500f, 800f))
        assertNull(nodes.tapLabel(2000f, 2000f))
    }

    @Test fun noticesWhenAnotherThingIsUnderTheTap() {
        val page = ScreenNode("Settings", null, null, null, Bounds(0, 0, 100, 500), false, false, true)
        val before = listOf(page, node("Battery, 73%", top = 100))
        assertEquals("Battery, 73%", before.at(50f, 120f)?.text) // the row, not the page around it
        assertTrue(sameTarget(before, listOf(page, node("Battery, 72%", top = 100)), 50f, 120f))
        assertFalse(sameTarget(before, listOf(page, node("Usage since last charge", top = 100)), 50f, 120f))
        assertFalse(sameTarget(before, listOf(page, node("Battery, 73%", top = 300)), 50f, 120f)) // it moved
        assertFalse(sameTarget(before, emptyList(), 50f, 120f))
        assertTrue(sameTarget(before, before, 900f, 900f)) // nothing there, before or now
    }
}

class TapAimTest {
    /** Samsung's Settings list as the Fold shows it: a clickable box per row, with a title and a subtitle inside. */
    private fun row(title: String, subtitle: String, top: Int) = listOf(
        ScreenNode(null, null, null, null, Bounds(40, top, 900, top + 140), true, false, false),
        ScreenNode(title, null, null, null, Bounds(140, top + 20, 500, top + 70), false, false, false),
        ScreenNode(subtitle, null, null, null, Bounds(140, top + 75, 800, top + 120), false, false, false),
    )
    private val list = listOf(
        ScreenNode("Settings", null, null, null, Bounds(40, 60, 400, 130), false, false, false),
        ScreenNode(null, null, null, null, Bounds(0, 0, 2160, 1856), true, false, true),
    ) + row("Software update", "Download and install", 1100) + row("Tips and user guide", "Useful tips, new features", 1250) +
        row("About phone", "Status, legal information, phone name", 1400) + row("Developer options", "Developer options", 1550)

    private fun aim(summary: String, x: Float, y: Float) = TapAim.correct(summary, x, y, list, 2160, 1856)?.text

    @Test fun movesANearMissToTheRowTheModelNamed() {
        assertEquals("About phone", aim("Tap 'About phone' to find the Android version.", 300f, 1355f))
    }

    @Test fun movesATapOnAnotherRowHoweverFar() {
        // From the Fold: it said this and tapped Software update.
        assertEquals("About phone", aim("About phone is visible in the Settings list. Open it to find the Android version.", 300f, 1170f))
    }

    @Test fun leavesGoodTapsAlone() {
        assertNull(aim("Tap 'About phone' to find the Android version.", 300f, 1500f)) // on the row, off the words
    }

    @Test fun aCommonWordIsNotAName() {
        // From the Fold: "Search" and "Alarm" pulled good taps onto a search box and a tab.
        fun button(text: String, l: Int, t: Int, r: Int, b: Int) = ScreenNode(text, null, null, null, Bounds(l, t, r, b), true, false, false)
        val clock = listOf(button("Alarm", 0, 1700, 300, 1800), button("6:30 AM Every day", 300, 1200, 2000, 1350), button("8:00 AM", 300, 1400, 2000, 1550))
        assertNull(TapAim.correct("The 6:30 AM alarm switch is off. I will open its row to verify it.", 1500f, 1286f, clock, 2160, 1972))
        val search = listOf(button("Search", 0, 100, 500, 200), button("What are you looking for?", 0, 1700, 900, 1800))
        assertNull(TapAim.correct("Search Settings for Android version.", 400f, 1750f, search, 2160, 1972))
        val rows = listOf(button("Battery", 0, 1000, 900, 1100), button("Display", 0, 1120, 900, 1220))
        assertEquals("Battery", TapAim.correct("Battery is visible. Open it to see the level.", 400f, 1170f, rows, 2160, 1972)?.text)
    }

    @Test fun leavesUnclearOnesAlone() {
        assertNull(aim("Software update is visible, but About phone is a better match.", 300f, 1355f)) // names two rows
        assertNull(aim("Open this row.", 300f, 1355f)) // names none
        assertNull(aim("Close the panel above About phone.", 300f, 400f)) // far off, on something without a label
        assertNull(aim("In Settings, open the menu.", 300f, 200f)) // a page title isn't a button
    }
}

class ProgressTest {
    private fun text(label: String, top: Int, id: String? = null) =
        ScreenNode(label, null, id, null, Bounds(40, top, 900, top + 100), true, false, false)
    private fun page(clock: String, vararg rows: String) =
        listOf(text(clock, 0, "com.android.systemui:id/clock"), ScreenNode(null, null, null, null, Bounds(0, 150, 1000, 1900), false, false, true)) +
            rows.mapIndexed { i, r -> text(r, 200 + i * 200) }

    @Test fun seesTheEndOfAList() {
        val end = page("7:43", "Device care", "Apps", "About phone")
        assertTrue(Progress.listStayed(end, page("7:44", "Device care", "Apps", "About phone")))
        assertTrue(Progress.listStayed(end, page("7:43", "Device care", "Apps", "About phone") + text("Paste", 1000))) // a menu popped up
        assertFalse(Progress.listStayed(page("7:43", "Display", "Battery", "Device care"), end))
    }

    @Test fun theClockIsNotProgress() {
        val rows = arrayOf("Connections", "Display", "Battery", "Device care", "Apps")
        assertTrue(Progress.sameScreen(page("7:43", *rows), page("7:44", *rows)))
        assertFalse(Progress.sameScreen(page("7:43", *rows), page("7:43", *rows.reversedArray())))
        assertFalse(Progress.sameScreen(page("7:43"), page("7:43"))) // nothing to read, so no way to tell
    }

    @Test fun spotsTheSameTapOnTheSameScreen() {
        fun key(y: Double, vararg rows: String) =
            Progress.key(Action.Click(NormPoint(389.0, y)), page("7:43", *rows, "Clock", "Camera", "Phone"), 1000, 2000)
        assertEquals(key(120.0, "Settings", "Maps"), key(125.0, "Settings", "Maps")) // slightly different spot, same button
        assertTrue(key(120.0, "Settings", "Maps") != key(220.0, "Settings", "Maps"))
        assertTrue(key(120.0, "Add", "1 item") != key(120.0, "Add", "2 items")) // tapping + again is progress
        assertNull(Progress.key(Action.NavigateBack, page("7:43", "Score"), 1000, 2000)) // a game: can't tell
    }
}

class SwipeTest {
    private val screen = Bounds(0, 0, 2160, 1972)

    @Test fun scrollsLikeTheHarnessOnAFullPage() {
        val s = Swipe.forScroll(ScrollDirection.DOWN, screen, listOf(Bounds(0, 200, 2160, 1972)))
        assertEquals(864f, s.y1 - s.y2, 1f) // 40% of the width, finger moving up
        assertEquals(1080f, s.x1)
    }

    @Test fun staysInTheListAboveTheKeyboard() {
        val list = Bounds(0, 420, 2160, 1972)
        val s = Swipe.forScroll(ScrollDirection.DOWN, Bounds(0, 0, 2160, 1100), listOf(list))
        assertTrue(s.y1 < 1100 && s.y2 > 420, "$s")
        assertTrue(s.y1 > s.y2)
    }

    @Test fun ignoresTinyLists() {
        val chips = Bounds(0, 100, 2160, 180)
        assertEquals(Swipe.forScroll(ScrollDirection.UP, screen, emptyList()), Swipe.forScroll(ScrollDirection.UP, screen, listOf(chips)))
    }
}

class AppTipsTest {
    @Test fun onlyWhenTheTaskIsAboutIt() {
        val s = "com.android.settings"
        assertEquals(1, AppTips.forTask(s, "tell me how much storage is free").size)
        assertEquals(1, AppTips.forTask(s, "tell me the Android version").size)
        assertEquals(0, AppTips.forTask(s, "find the battery percentage").size)
        assertEquals(0, AppTips.forTask("com.whatsapp", "how much storage is free").size)
    }
}

class SettlingTest {
    @Test fun aQuietScreenRightAfterATapIsNotDone() {
        // The bug on the Fold: the last change was long ago, and the tap hadn't taken effect yet.
        assertFalse(Settling.isDone(now = 10_100, actedAt = 10_000, lastEventAt = 5_000, lastPageAt = 5_000))
        assertFalse(Settling.isDone(now = 10_900, actedAt = 10_000, lastEventAt = 5_000, lastPageAt = 5_000))
    }

    @Test fun waitsForThePageToOpenAndGoQuiet() {
        assertFalse(Settling.isDone(now = 10_450, actedAt = 10_000, lastEventAt = 10_150, lastPageAt = 10_150)) // still opening
        assertFalse(Settling.isDone(now = 10_800, actedAt = 10_000, lastEventAt = 10_700, lastPageAt = 10_150)) // still loading
        assertTrue(Settling.isDone(now = 10_960, actedAt = 10_000, lastEventAt = 10_700, lastPageAt = 10_150))
    }

    @Test fun givesUpOnATapThatDoesNothing() {
        assertTrue(Settling.isDone(now = 11_000, actedAt = 10_000, lastEventAt = 5_000, lastPageAt = 5_000))
    }

    @Test fun anIdleScreenIsDoneAtOnce() {
        assertTrue(Settling.isDone(now = 60_000, actedAt = 10_000, lastEventAt = 11_000, lastPageAt = 10_500))
    }
}

class SafetyPolicyTest {
    @Test fun blocksPayments() {
        assertIs<Verdict.Block>(SafetyPolicy.checkTap("Place order", ""))
        assertIs<Verdict.Block>(SafetyPolicy.checkTap("Pay now", ""))
        assertIs<Verdict.Block>(SafetyPolicy.checkTap("Next", "Card number\nCVV"))
        assertIs<Verdict.Block>(SafetyPolicy.checkType("Password", ""))
    }

    @Test fun confirmsSends() {
        assertIs<Verdict.Confirm>(SafetyPolicy.checkTap("Send", "Message"))
        assertIs<Verdict.Confirm>(SafetyPolicy.checkTap("Delete", ""))
    }

    @Test fun confirmsOrdersAndBookings() {
        for (l in listOf("Order", "Order online", "DoorDash", "Reserve a table", "Add to cart", "Uber Eats Delivery")) {
            assertIs<Verdict.Confirm>(SafetyPolicy.checkTap(l, "Maps"), l)
        }
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("Menu", "Maps\nOrder online"))
    }

    @Test fun switchesAreOnlyFlippedOnRequest() {
        for (c in listOf("turn on Bluetooth", "set an alarm for 7", "mute the phone")) assertTrue(SafetyPolicy.mayFlipSwitches(c), c)
        for (c in listOf("tell me if any alarm is on", "tell me what the screen timeout is set to", "is dark mode turned on", "show me the NFC setting")) {
            assertFalse(SafetyPolicy.mayFlipSwitches(c), c)
        }
        val row = ScreenNode("NFC", null, null, null, Bounds(0, 0, 800, 100), true, false, false)
        val switch = ScreenNode(null, "NFC", null, null, Bounds(800, 0, 1000, 100), true, false, false, checkable = true)
        val list = ScreenNode(null, null, null, null, Bounds(0, 0, 1000, 900), false, false, true)
        val nodes = listOf(list, switch, row)
        assertTrue(nodes.isSwitch(900f, 50f))
        assertFalse(nodes.isSwitch(300f, 50f))
        assertEquals(row, NodeMatcher.find("NFC", nodes)) // the row, never the switch with the same name
        assertEquals(Bounds(0, 0, 1000, 100), NodeMatcher.line(switch, nodes)) // the circle goes around both
    }

    @Test fun confirmsSystemChanges() {
        for (l in listOf("Check for updates", "Install", "Restart now", "Reset all settings", "Optimize now", "Uninstall")) {
            assertIs<Verdict.Confirm>(SafetyPolicy.checkTap(l, "Settings"), l)
        }
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("Software update", "Settings")) // only opens a page
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("Clear query", "Settings"))
    }

    @Test fun paymentAppIconsDontBlockTheHomeScreen() {
        val home = "Maps\nGoogle Pay\nPhotos"
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("Maps", home, onHomeScreen = true))
        assertIs<Verdict.Block>(SafetyPolicy.checkTap("Maps", home))
        assertIs<Verdict.Block>(SafetyPolicy.checkTap("Buy now", home, onHomeScreen = true))
    }

    @Test fun enterOnlyRunsFreelyInSearchBoxes() {
        assertEquals(Verdict.Allow, SafetyPolicy.checkEnter("Search here com.google.android.apps.maps:id/search_box", ""))
        assertIs<Verdict.Confirm>(SafetyPolicy.checkEnter("Message", ""))
        assertIs<Verdict.Confirm>(SafetyPolicy.checkEnter(null, ""))
        assertIs<Verdict.Block>(SafetyPolicy.checkEnter("Search", "Card number"))
    }

    @Test fun onlyAClearYesCounts() {
        for (a in listOf("yes", "Yeah, go ahead", "sure")) assertTrue(SafetyPolicy.isYes(a), a)
        for (a in listOf(null, "", "no", "don't do it", "I'm not sure", "yes wait stop")) assertTrue(!SafetyPolicy.isYes(a), "$a")
    }

    @Test fun allowsOrdinaryTaps() {
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("Menu", "Ramen Shop\nMenu\nPhotos"))
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("Payments info", ""))
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap(null, "Home"))
        assertTrue(SafetyPolicy.checkType("Search", "") == Verdict.Allow)
    }

    @Test fun letsSearchFieldsBeTapped() {
        // Facebook Marketplace's search box
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("What do you want to buy?", "Marketplace"))
        assertEquals(Verdict.Allow, SafetyPolicy.checkEnter("What do you want to buy?", "Marketplace"))
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("Search for something to buy", "Marketplace"))
        assertEquals(Verdict.Allow, SafetyPolicy.checkTap("Write a reply", "Chat", textField = true))
        assertIs<Verdict.Block>(SafetyPolicy.checkTap("Buy", "Marketplace"))
        assertTrue(SafetyPolicy.isSearch("Search for audio file", "What do you want to buy?"))
        assertTrue(!SafetyPolicy.isSearch("tell Sam I'm late", "Search") && !SafetyPolicy.isSearch("find Sam and say hi", "Message") && !SafetyPolicy.isSearch("search for cats", null))
        assertIs<Verdict.Block>(SafetyPolicy.checkTap("Search", "Card number", textField = true))

        fun node(l: Int, r: Int, text: String, click: Boolean, edit: Boolean) = ScreenNode(text, null, null, null, Bounds(l, 0, r, 100), click, edit, false)
        val chat = listOf(node(0, 1000, "Write a reply", true, true), node(900, 1000, "Send", true, false))
        assertTrue(chat.isTextField(400f, 50f) && !chat.isTextField(950f, 50f) && !chat.isTextField(400f, 500f))
    }
}
