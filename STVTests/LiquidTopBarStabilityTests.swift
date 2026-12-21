import SwiftUI
import UIKit
import XCTest
@testable import STV

/// 回归测试：切换 `liquidTopBar(collapsible:)` 时必须保持视图结构稳定，不能重建内容或顶栏子树（避免搜索框失焦）。
@MainActor
final class LiquidTopBarStabilityTests: XCTestCase {
    private final class ProbeCounters {
        var barMakeCount = 0
        var barDismantleCount = 0
        var contentMakeCount = 0
        var contentDismantleCount = 0
    }

    private struct LifecycleProbe: UIViewRepresentable {
        let onMake: () -> Void
        let onDismantle: () -> Void

        func makeUIView(context: Context) -> UIView {
            onMake()
            return UIView(frame: .zero)
        }

        func updateUIView(_ uiView: UIView, context: Context) {}

        static func dismantleUIView(_ uiView: UIView, coordinator: Coordinator) {
            coordinator.onDismantle()
        }

        final class Coordinator {
            let onDismantle: () -> Void
            init(onDismantle: @escaping () -> Void) { self.onDismantle = onDismantle }
        }

        func makeCoordinator() -> Coordinator {
            Coordinator(onDismantle: onDismantle)
        }
    }

    private struct HostView: View {
        @Binding var collapsible: Bool
        let counters: ProbeCounters

        var body: some View {
            ScrollView {
                VStack {
                    LifecycleProbe(
                        onMake: { counters.contentMakeCount += 1 },
                        onDismantle: { counters.contentDismantleCount += 1 }
                    )
                    .frame(height: 100)
                }
            }
            .liquidTopBar(collapsible: collapsible) {
                HStack {
                    Text("搜索")
                    LifecycleProbe(
                        onMake: { counters.barMakeCount += 1 },
                        onDismantle: { counters.barDismantleCount += 1 }
                    )
                    .frame(width: 20, height: 44)
                }
            }
        }
    }

    func testLiquidTopBarDoesNotUseConditionalContentType() {
        let fixed = Text("content").liquidTopBar(collapsible: false) { Text("bar") }
        let collapsible = Text("content").liquidTopBar(collapsible: true) { Text("bar") }
        let fixedType = String(describing: type(of: fixed))
        let collapsibleType = String(describing: type(of: collapsible))

        XCTAssertEqual(fixedType, collapsibleType)
        XCTAssertFalse(fixedType.contains("_ConditionalContent"), "liquidTopBar 不应按 collapsible 分支切换不同视图结构: \(fixedType)")
    }

    func testTogglingCollapsibleKeepsBarAndContentSubtreeIdentity() {
        let counters = ProbeCounters()
        var collapsible = true
        let binding = Binding(get: { collapsible }, set: { collapsible = $0 })

        let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 390, height: 844))
        let host = UIHostingController(rootView: HostView(collapsible: binding, counters: counters))
        window.rootViewController = host
        window.makeKeyAndVisible()
        host.view.layoutIfNeeded()
        RunLoop.main.run(until: Date().addingTimeInterval(0.05))

        XCTAssertEqual(counters.barMakeCount, 1)
        XCTAssertEqual(counters.contentMakeCount, 1)

        collapsible = false
        host.rootView = HostView(collapsible: binding, counters: counters)
        host.view.layoutIfNeeded()
        RunLoop.main.run(until: Date().addingTimeInterval(0.05))

        collapsible = true
        host.rootView = HostView(collapsible: binding, counters: counters)
        host.view.layoutIfNeeded()
        RunLoop.main.run(until: Date().addingTimeInterval(0.05))

        XCTAssertEqual(counters.barMakeCount, 1, "切换 collapsible 时顶栏子树不得重建")
        XCTAssertEqual(counters.barDismantleCount, 0, "切换 collapsible 时顶栏子树不得销毁")
        XCTAssertEqual(counters.contentMakeCount, 1, "切换 collapsible 时内容子树不得重建")
        XCTAssertEqual(counters.contentDismantleCount, 0, "切换 collapsible 时内容子树不得销毁")
    }

    private struct ZoomPushHostView: View {
        @State var path: [String] = []
        @State var query = "test"
        @State var submitted = "test"
        @FocusState var searchFocused: Bool
        let counters: ProbeCounters
        let onReady: (_ focus: @escaping () -> Void, _ push: @escaping () -> Void, _ pop: @escaping () -> Void) -> Void
        @Namespace private var ns

        var body: some View {
            NavigationStack(path: $path) {
                ScrollView {
                    VStack(spacing: 12) {
                        LifecycleProbe(
                            onMake: { counters.contentMakeCount += 1 },
                            onDismantle: { counters.contentDismantleCount += 1 }
                        )
                        .frame(height: 40)

                        NavigationLink(value: "series-1") {
                            RoundedRectangle(cornerRadius: 12)
                                .fill(Color.blue)
                                .frame(width: 120, height: 160)
                                .zoomSource("series-1", ns)
                        }
                    }
                    .frame(maxWidth: .infinity)
                }
                .liquidTopBar(collapsible: !searchFocused && !submitted.isEmpty) {
                    HStack {
                        TextField("搜索", text: $query)
                            .focused($searchFocused)
                        LifecycleProbe(
                            onMake: { counters.barMakeCount += 1 },
                            onDismantle: { counters.barDismantleCount += 1 }
                        )
                        .frame(width: 20, height: 44)
                    }
                }
                .navigationDestination(for: String.self) { id in
                    VStack {
                        Text("Detail \(id)")
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .continuityZoomDestination(id, in: ns)
                }
            }
            .environment(\.zoomNS, ns)
            .onAppear {
                onReady(
                    { searchFocused = true },
                    { path.append("series-1") },
                    { if !path.isEmpty { path.removeLast() } }
                )
            }
        }
    }

    func testNavigationZoomPushAndPopWhileCollapsibleTogglesKeepsSourceAndReturnsCleanly() async throws {
        guard let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first else {
            XCTFail("Expected active UIWindowScene")
            return
        }

        let counters = ProbeCounters()
        var focusAction: (() -> Void)?
        var pushAction: (() -> Void)?
        var popAction: (() -> Void)?

        let host = UIHostingController(
            rootView: ZoomPushHostView(counters: counters) { focus, push, pop in
                focusAction = focus
                pushAction = push
                popAction = pop
            }
        )
        let window = UIWindow(windowScene: scene)
        window.frame = scene.coordinateSpace.bounds
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer {
            window.isHidden = true
            window.rootViewController = nil
        }

        try await Task.sleep(for: .milliseconds(250))
        XCTAssertEqual(counters.barMakeCount, 1)
        XCTAssertEqual(counters.contentMakeCount, 1)

        func findNav(_ vc: UIViewController) -> UINavigationController? {
            if let nav = vc as? UINavigationController { return nav }
            for child in vc.children {
                if let found = findNav(child) { return found }
            }
            return nil
        }

        let nav = try XCTUnwrap(findNav(host), "Expected UINavigationController inside NavigationStack")
        XCTAssertEqual(nav.viewControllers.count, 1)

        // Simulate keyboard open (`searchFocused == true`, `collapsible == false`),
        // then pushing detail while keyboard is up and letting UIKit resign focus on push.
        focusAction?()
        try await Task.sleep(for: .milliseconds(300))
        pushAction?()

        for _ in 0..<40 {
            if nav.viewControllers.count == 2 && nav.transitionCoordinator == nil { break }
            try await Task.sleep(for: .milliseconds(50))
        }

        XCTAssertEqual(nav.viewControllers.count, 2, "Detail should push cleanly")
        XCTAssertNil(nav.transitionCoordinator, "Push transition must finish cleanly")
        XCTAssertEqual(counters.contentMakeCount, 1, "Push + focus resign must not rebuild search ScrollView/zoomSource")
        XCTAssertEqual(counters.contentDismantleCount, 0, "Push + focus resign must not dismantle search ScrollView/zoomSource")

        // Pop back via zoom transition and verify transition completes without freezing.
        popAction?()
        for _ in 0..<40 {
            if nav.viewControllers.count == 1 && nav.transitionCoordinator == nil { break }
            try await Task.sleep(for: .milliseconds(50))
        }

        XCTAssertEqual(nav.viewControllers.count, 1, "Zoom pop back to search must complete cleanly")
        XCTAssertNil(nav.transitionCoordinator, "Navigation transition must not remain stuck after zoom pop")
        XCTAssertEqual(counters.barMakeCount, 1)
        XCTAssertEqual(counters.barDismantleCount, 0)
        XCTAssertEqual(counters.contentMakeCount, 1)
        XCTAssertEqual(counters.contentDismantleCount, 0)
    }
}
