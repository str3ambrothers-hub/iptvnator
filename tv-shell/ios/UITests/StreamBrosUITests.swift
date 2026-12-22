import XCTest

/// Signs in with a test account (from the TEST_USER / TEST_PASS repository secrets) and walks through the app.
/// Output goes to /tmp/uitest.log on the build machine. It only writes the app's own button and field names,
/// counts and pass/fail: no stream names, no server addresses, no account details.
final class StreamBrosUITests: XCTestCase {
    let app = XCUIApplication()
    let logPath = "/tmp/uitest.log"

    func say(_ text: String) {
        let line = "UITEST \(Date().formatted(date: .omitted, time: .standard)): \(text)\n"
        NSLog("%@", line)
        if let h = FileHandle(forWritingAtPath: logPath) { h.seekToEndOfFile(); h.write(Data(line.utf8)); try? h.close() }
        else { try? line.write(toFile: logPath, atomically: true, encoding: .utf8) }
    }

    func names(_ query: XCUIElementQuery, limit: Int = 40) -> String {
        // Elements of a web page come and go while this runs, so read each one through a snapshot and skip the ones that vanished.
        query.allElementsBoundByIndex.prefix(limit).compactMap { (try? $0.snapshot())?.label }
            .filter { !$0.isEmpty && $0.count <= 40 }.joined(separator: " | ")
    }

    func waitFor(_ predicate: String, timeout: TimeInterval) -> XCUIElement? {
        let el = app.descendants(matching: .any).matching(NSPredicate(format: predicate)).firstMatch
        return el.waitForExistence(timeout: timeout) ? el : nil
    }

    func testSignInAndBrowse() throws {
        continueAfterFailure = true
        let env = ProcessInfo.processInfo.environment
        let user = env["TEST_USER"] ?? ""
        let pass = env["TEST_PASS"] ?? ""
        XCTAssertFalse(user.isEmpty || pass.isEmpty, "TEST_USER / TEST_PASS are not set")
        try? FileManager.default.removeItem(atPath: logPath)

        app.launch()
        say("app launched")
        guard waitFor("label CONTAINS 'Welcome to StreamBros'", timeout: 300) != nil else {
            say("FAIL: welcome screen did not appear in 5 minutes"); XCTFail("no welcome screen"); return
        }
        say("welcome screen is showing")
        say("buttons: " + names(app.buttons))

        guard let add = waitFor("label CONTAINS 'Add Your First Playlist'", timeout: 30) else {
            say("FAIL: no add-playlist button"); XCTFail("no add button"); return
        }
        add.tap()
        sleep(6)
        say("after tapping add: buttons: " + names(app.buttons))
        say("after tapping add: text fields: \(app.textFields.count), secure fields: \(app.secureTextFields.count)")
        say("after tapping add: texts: " + names(app.staticTexts, limit: 60))

        let field = app.textFields.firstMatch
        let secure = app.secureTextFields.firstMatch
        guard field.waitForExistence(timeout: 30), secure.exists else {
            say("FAIL: sign-in fields not found"); XCTFail("no sign-in fields"); return
        }
        say("text field labels: " + names(app.textFields))
        field.tap(); field.typeText(user)
        secure.tap(); secure.typeText(pass)
        say("typed the test account")
        // Hide the keyboard so the buttons under it can be tapped.
        if app.keyboards.buttons["return"].exists { app.keyboards.buttons["return"].tap() }
        else if app.keyboards.buttons["Done"].exists { app.keyboards.buttons["Done"].tap() }
        say("buttons now: " + names(app.buttons))

        let submit = app.buttons.matching(NSPredicate(format: "label MATCHES[c] '.*(sign in|log in|login|connect|import|save).*'")).allElementsBoundByIndex.last
            ?? app.buttons.matching(NSPredicate(format: "label MATCHES[c] '.*(add).*'")).allElementsBoundByIndex.last
        if let submit = submit {
            say("tapping button: \(submit.label)")
            submit.tap()
        } else { say("FAIL: no submit button found"); XCTFail("no submit"); return }

        // The page loads the account (slow on this machine): wait for the movies entry.
        let movies = waitFor("label CONTAINS 'Movies'", timeout: 240)
        sleep(5)
        say("after sign-in: buttons: " + names(app.buttons))
        say(movies != nil ? "PASS: signed in, a Movies entry is showing" : "FAIL: no Movies entry after sign-in")
        XCTAssertNotNil(movies)
    }
}
