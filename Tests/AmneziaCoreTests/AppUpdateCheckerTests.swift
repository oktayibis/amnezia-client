import XCTest
@testable import AmneziaCore

final class AppUpdateCheckerTests: XCTestCase {
    func testSemverComparison() {
        XCTAssertTrue(AppUpdateChecker.isNewerVersion("0.3.4", than: "0.3.3"))
        XCTAssertTrue(AppUpdateChecker.isNewerVersion("v1.0.0", than: "0.9.9"))
        XCTAssertFalse(AppUpdateChecker.isNewerVersion("0.3.3", than: "0.3.3"))
        XCTAssertFalse(AppUpdateChecker.isNewerVersion("0.3.2", than: "0.3.3"))
        XCTAssertFalse(AppUpdateChecker.isNewerVersion("0.3.3-beta.1", than: "0.3.3"))
    }
}
