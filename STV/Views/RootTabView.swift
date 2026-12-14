import SwiftUI
import UIKit

/// Pure visibility & self-healing rules for the root floating tab bar / navigation rail.
enum RootTabNavVisibility {
    static func shouldShowNav(pathIsEmpty: Bool, atRoot: Bool) -> Bool {
        pathIsEmpty && atRoot
    }

    /// True when UIKit's `UINavigationController` has already settled at root (`count <= 1`),
    /// no push/pop transition is in flight, yet SwiftUI's `NavigationPath` stayed non-empty (desync).
    static func shouldHealStalePath(navStackCount: Int, pathIsEmpty: Bool, hasActiveTransition: Bool) -> Bool {
        navStackCount <= 1 && !pathIsEmpty && !hasActiveTransition
    }
}

private struct RootTabActiveKey: EnvironmentKey { static let defaultValue = true }
extension EnvironmentValues {
    var rootTabActive: Bool {
        get { self[RootTabActiveKey.self] }
        set { self[RootTabActiveKey.self] = newValue }
    }
}

/// 四个根页面 + 窄屏底部悬浮玻璃胶囊 / 平板宽屏左侧悬浮玻璃导航轨（系统 TabBar 隐藏）。
/// 导航栏只在根页面显示；进入详情 / 播放器等二级页面时隐藏。
struct RootTabView: View {
    struct TabItem: Identifiable, Equatable {
        let id: Int
        let title: String
        let symbol: String
    }

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ObservedObject private var musicPlayer = MusicPlayerEngine.shared
    @ObservedObject private var novelAudio = NovelAudioEngine.shared
    @ObservedObject private var gate = SourceGate.shared
    @ObservedObject private var theme = AppThemeStore.shared
    @State private var tab: Int
    @State private var previousTab: Int
    @State private var outgoingTab: Int = -1
    @State private var tabDirection: CGFloat = 0
    @State private var mountedTabs: Set<Int>
    @State private var paths = [NavigationPath(), NavigationPath(), NavigationPath(), NavigationPath(), NavigationPath(), NavigationPath(), NavigationPath()]
    @State private var atRoot = Array(repeating: true, count: 7)
    @State private var scrollTopTick = Array(repeating: 0, count: 7)
    @State private var musicDragProgress: CGFloat = 0
    @Namespace private var musicPlayerNS

    static let tvboxTabId = 1
    static let musicTabId = 3
    static let profileTabId = 4
    static let searchTabId = 5
    static let novelTabId = 6

    static func visibleItems(showTVBox: Bool = false, showMusic: Bool, showNovel: Bool = true) -> [TabItem] {
        var list: [TabItem] = [
            TabItem(id: 0, title: "首页", symbol: "house.fill"),
        ]
        if showTVBox {
            list.append(TabItem(id: tvboxTabId, title: "TVBox", symbol: "tv.fill"))
        }
        list.append(TabItem(id: 2, title: "找剧", symbol: "square.grid.2x2.fill"))
        if showMusic {
            list.append(TabItem(id: musicTabId, title: "音乐", symbol: "music.note"))
        }
        if showNovel {
            list.append(TabItem(id: novelTabId, title: "小说", symbol: "book.closed.fill"))
        }
        list.append(TabItem(id: profileTabId, title: "我的", symbol: "person.crop.circle.fill"))
        return list
    }

    init() {
        let env = ProcessInfo.processInfo.environment
        let initial: Int
        if env["STV_HOME_TAB"] == "music" || env["STV_HOME_SRC"] == "music" {
            initial = Self.musicTabId
        } else if env["STV_HOME_TAB"] == "novel" || env["STV_HOME_SRC"] == "novel" {
            initial = Self.novelTabId
        } else if let raw = env["STV_TAB"], let idx = Int(raw), (0...Self.novelTabId).contains(idx) {
            initial = idx
        } else {
            initial = 0
        }
        _tab = State(initialValue: initial)
        _previousTab = State(initialValue: initial)
        _mountedTabs = State(initialValue: [initial])
    }
    var body: some View {
        GeometryReader { geo in
            let metrics = LayoutMetrics(width: geo.size.width, height: geo.size.height)
            let navItems = Self.visibleItems(showTVBox: gate.showTVBoxTab, showMusic: gate.showMusicTab, showNovel: gate.showNovelTab)
            let useNativeLiquidTabBar: Bool = {
                #if compiler(>=6.2)
                if #available(iOS 26.0, *) {
                    return theme.visualTheme == .liquidGlass
                }
                #endif
                return false
            }()
            let showNav = RootTabNavVisibility.shouldShowNav(pathIsEmpty: paths[tab].isEmpty, atRoot: atRoot[tab])
            let showRail = showNav && metrics.useRail && !useNativeLiquidTabBar
            let showBottomBar = showNav && !metrics.useRail && !useNativeLiquidTabBar
            let rootBg = STVTheme.bg
            let playerExpanded = musicPlayer.showFullPlayer
            let clampedDrag = min(max(musicDragProgress, 0), 1)
            let rootScale: CGFloat = (!playerExpanded || reduceMotion) ? 1.0 : (0.94 + 0.06 * clampedDrag)
            let rootCorner: CGFloat = (!playerExpanded || reduceMotion) ? 0 : (18 * (1 - clampedDrag))
            let rootDim: Double = playerExpanded ? (0.30 * Double(1 - clampedDrag)) : 0
            ZStack {
                ZStack(alignment: .leading) {
                    Group {
                        #if compiler(>=6.2)
                        if #available(iOS 26.0, *), useNativeLiquidTabBar {
                            nativeLiquidTabView(navItems: navItems, playerExpanded: playerExpanded)
                        } else {
                            customTabContainer(metrics: metrics)
                        }
                        #else
                        customTabContainer(metrics: metrics)
                        #endif
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(rootBg.ignoresSafeArea())
                    .tint(STVTheme.accent)
                    .overlay(alignment: .bottom) {
                        if !useNativeLiquidTabBar {
                            ZStack(alignment: .bottom) {
                                // Keep GlassTabBar stably mounted on compact widths instead of tearing down /
                                // re-inserting LiquidGlassGroup mid-swipe-back, which can leave the bar invisible on iOS 18/26.
                                if !metrics.useRail {
                                    GlassTabBar(selection: $tab, items: navItems) { i in
                                        handleTabReselect(i)
                                    }
                                    .opacity(showBottomBar ? 1 : 0)
                                    .offset(y: showBottomBar ? 0 : (reduceMotion ? 0 : 96))
                                    .allowsHitTesting(showBottomBar)
                                    .accessibilityHidden(!showBottomBar)
                                    .animation(DS.motion(DS.select, reduce: reduceMotion), value: showBottomBar)
                                }
                                if !metrics.useRail && novelAudio.shouldShowGlobalMiniBar && !playerExpanded {
                                    NovelAudioMiniPlayerBar()
                                        .frame(maxWidth: 440)
                                        .padding(.horizontal, 16)
                                        .padding(.bottom, showBottomBar ? 64 : 10)
                                        .transition(DS.transition(.move(edge: .bottom).combined(with: .opacity), reduce: reduceMotion))
                                        .animation(DS.motion(DS.select, reduce: reduceMotion), value: showBottomBar)
                                } else if !metrics.useRail && musicPlayer.shouldShowGlobalMiniBar && !playerExpanded {
                                    MusicMiniPlayerBar(playerNS: musicPlayerNS)
                                        .frame(maxWidth: 440)
                                        .padding(.horizontal, 16)
                                        .padding(.bottom, showBottomBar ? 64 : 10)
                                        .transition(DS.transition(.move(edge: .bottom).combined(with: .opacity), reduce: reduceMotion))
                                        .animation(DS.motion(DS.select, reduce: reduceMotion), value: showBottomBar)
                                }
                            }
                            .animation(DS.motion(DS.select, reduce: reduceMotion), value: musicPlayer.shouldShowGlobalMiniBar)
                            .animation(DS.motion(DS.select, reduce: reduceMotion), value: novelAudio.shouldShowGlobalMiniBar)
                        }
                    }
                    .overlay(alignment: .bottomTrailing) {
                        if !useNativeLiquidTabBar && metrics.useRail && novelAudio.shouldShowGlobalMiniBar && !playerExpanded {
                            NovelAudioMiniPlayerBar()
                                .frame(maxWidth: 360)
                                .padding(.trailing, 20)
                                .padding(.bottom, 16)
                                .transition(DS.transition(.move(edge: .bottom).combined(with: .opacity), reduce: reduceMotion))
                        } else if !useNativeLiquidTabBar && metrics.useRail && musicPlayer.shouldShowGlobalMiniBar && !playerExpanded {
                            MusicMiniPlayerBar(playerNS: musicPlayerNS)
                                .frame(maxWidth: 560)
                                .padding(.trailing, 20)
                                .padding(.bottom, 14)
                                .transition(DS.transition(.move(edge: .bottom).combined(with: .opacity), reduce: reduceMotion))
                        }
                    }
                    .compatOnChange(of: tab) { next in
                        let oldIdx = navItems.firstIndex(where: { $0.id == previousTab }) ?? previousTab
                        let newIdx = navItems.firstIndex(where: { $0.id == next }) ?? next
                        tabDirection = newIdx >= oldIdx ? 1 : -1
                        outgoingTab = previousTab
                        previousTab = next
                        mountedTabs.insert(next)
                    }
                    .compatOnChange(of: musicPlayer.showFullPlayer) { open in
                        if open { musicDragProgress = 0 }
                    }
                    .compatOnChange(of: gate.showMusicTab) { on in
                        if !on && tab == Self.musicTabId { tab = 0 }
                    }
                    .compatOnChange(of: gate.showNovelTab) { on in
                        if !on && tab == Self.novelTabId { tab = 0 }
                    }
                    .compatOnChange(of: gate.showTVBoxTab) { on in
                        if !on && tab == Self.tvboxTabId { tab = 0 }
                    }
                    .compatOnChange(of: colorScheme) { _ in
                        StatusBarGate.shared.refreshAppearance()
                    }
                    if !useNativeLiquidTabBar && metrics.useRail {
                        GlassNavigationRail(selection: $tab, items: navItems, searchTag: Self.searchTabId) { i in
                            handleTabReselect(i)
                        }
                        .opacity(showRail ? 1 : 0)
                        .offset(x: showRail ? 0 : (reduceMotion ? 0 : -88))
                        .allowsHitTesting(showRail)
                        .accessibilityHidden(!showRail)
                        .animation(DS.motion(DS.select, reduce: reduceMotion), value: showRail)
                    }
                }
                .clipShape(UnclippedOrRoundedShape(radius: rootCorner))
                .scaleEffect(rootScale)
                .overlay {
                    if rootDim > 0.001 {
                        Color.black.opacity(rootDim)
                            .ignoresSafeArea()
                            .allowsHitTesting(false)
                    }
                }
                .animation(DS.motion(DS.continuityExpand, reduce: reduceMotion), value: playerExpanded)

                if playerExpanded {
                    MusicNowPlayingView(
                        playerNS: musicPlayerNS,
                        interactiveDragProgress: $musicDragProgress,
                        onDismiss: {
                            withAnimation(DS.motion(DS.continuityExpand, reduce: reduceMotion)) {
                                musicDragProgress = 1
                                musicPlayer.showFullPlayer = false
                            }
                        }
                    )
                    .transition(.opacity)
                    .zIndex(100)
                }
            }
            .environment(\.layoutMetrics, metrics)
            .animation(DS.motion(DS.continuityExpand, reduce: reduceMotion), value: playerExpanded)
        }
        .onAppear {
            Router.handler = { r in paths[tab].append(r) }
            #if DEBUG
            if ProcessInfo.processInfo.environment["STV_TD_OPEN"] == "1" { Router.push(.tdlib) }
            #endif
        }
        // Cold start: restore a saved TDLib login (no network login, nothing is sent).
        .task { await TDLibService.shared.bootstrap() }
        .fullScreenCover(isPresented: $novelAudio.showFullPlayer) {
            if let session = novelAudio.session {
                switch session {
                case let .plugin(pluginID, book, chapters, shelfBook):
                    PluginNovelAudioView(
                        pluginID: pluginID,
                        book: book,
                        chapters: chapters,
                        startIndex: novelAudio.chapterIndex,
                        shelfBook: shelfBook,
                        startPositionSec: novelAudio.elapsed
                    )
                case let .legado(source, book, chapters, shelfBook):
                    NovelMediaPlayer(
                        source: source,
                        chapters: chapters,
                        startIndex: novelAudio.chapterIndex,
                        book: book,
                        shelfBook: shelfBook,
                        startPositionSec: novelAudio.elapsed
                    )
                }
            }
        }
    }

    /// Re-selecting the active tab pops back to root first; when already at root, smoothly scrolls to top (#122).
    private func handleTabReselect(_ idx: Int) {
        guard idx == tab, paths.indices.contains(idx) else { return }
        if !paths[idx].isEmpty || !atRoot[idx] {
            paths[idx] = NavigationPath()
        } else {
            scrollTopTick[idx] += 1
        }
    }

    @ViewBuilder
    private func customTabContainer(metrics: LayoutMetrics) -> some View {
        // Deterministic lazy-mounted tab container for iOS 16–25, Doodle theme, and wide-screen rail mode.
        ZStack {
            let railInset: CGFloat = metrics.useRail ? metrics.railWidth : 0
            tabSlot(0, reserveBottomBar: !metrics.useRail, leadingRail: railInset) { HomeView() }
            if gate.showTVBoxTab {
                tabSlot(Self.tvboxTabId, reserveBottomBar: !metrics.useRail, leadingRail: railInset) { TVBoxHubView() }
            }
            tabSlot(2, reserveBottomBar: !metrics.useRail, leadingRail: railInset) { CategoryView() }
            if gate.showMusicTab {
                tabSlot(Self.musicTabId, reserveBottomBar: !metrics.useRail, leadingRail: railInset) { MusicHomeView(isRootTab: true) }
            }
            if gate.showNovelTab {
                tabSlot(Self.novelTabId, reserveBottomBar: !metrics.useRail, leadingRail: railInset) { NovelHomeView(embedded: false) }
            }
            tabSlot(Self.profileTabId, reserveBottomBar: !metrics.useRail, leadingRail: railInset) { ProfileView() }
            tabSlot(Self.searchTabId, reserveBottomBar: !metrics.useRail, leadingRail: railInset) { SearchView() }
        }
    }

    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    @ViewBuilder
    private func nativeLiquidTabView(navItems: [TabItem], playerExpanded: Bool) -> some View {
        let selectionBinding = Binding<Int>(
            get: { tab },
            set: { next in
                if next == tab {
                    handleTabReselect(next)
                } else {
                    tab = next
                }
            }
        )
        let showNovelMini = novelAudio.shouldShowGlobalMiniBar && !playerExpanded
        let showMusicMini = !showNovelMini && musicPlayer.shouldShowGlobalMiniBar && !playerExpanded
        let hasAccessory = showNovelMini || showMusicMini

        TabView(selection: selectionBinding) {
            ForEach(navItems) { item in
                Tab(item.title, systemImage: item.symbol, value: item.id) {
                    nativeTabStack(item.id)
                }
            }
        }
        .tabViewStyle(.sidebarAdaptable)
        .tabBarMinimizeBehavior(.onScrollDown)
        .modifier(NativeLiquidTabAccessoryModifier(
            isEnabled: hasAccessory,
            showNovelMini: showNovelMini,
            musicPlayerNS: musicPlayerNS
        ))
    }

    @available(iOS 26.0, *)
    @ViewBuilder
    private func nativeTabStack(_ idx: Int) -> some View {
        let active = tab == idx
        Stack(
            path: $paths[idx],
            isActive: active,
            hideSystemTabBar: false,
            reserveBottomBar: false,
            leadingRail: 0,
            scrollTopTick: scrollTopTick[idx],
            onAtRootChange: { isAtRoot in
                if atRoot[idx] != isAtRoot { atRoot[idx] = isAtRoot }
            }
        ) {
            nativeTabRootContent(idx)
        }
        .environment(\.rootTabActive, active)
    }

    @available(iOS 26.0, *)
    @ViewBuilder
    private func nativeTabRootContent(_ idx: Int) -> some View {
        switch idx {
        case 0: HomeView()
        case Self.tvboxTabId: TVBoxHubView()
        case 2: CategoryView()
        case Self.musicTabId: MusicHomeView(isRootTab: true)
        case Self.novelTabId: NovelHomeView(embedded: false)
        case Self.profileTabId: ProfileView()
        default: SearchView()
        }
    }
    #endif

    @ViewBuilder
    private func tabSlot<V: View>(_ idx: Int, reserveBottomBar: Bool, leadingRail: CGFloat, @ViewBuilder content: () -> V) -> some View {
        if mountedTabs.contains(idx) || tab == idx {
            let active = tab == idx
            let slideOffset: CGFloat = (active || reduceMotion) ? 0 : (idx == outgoingTab ? -tabDirection * 18 : tabDirection * 18)
            Stack(
                path: $paths[idx],
                isActive: active,
                reserveBottomBar: reserveBottomBar,
                leadingRail: leadingRail,
                scrollTopTick: scrollTopTick[idx],
                onAtRootChange: { isAtRoot in
                    if atRoot[idx] != isAtRoot { atRoot[idx] = isAtRoot }
                },
                content: content
            )
                .environment(\.rootTabActive, active)
                .opacity(active ? 1 : 0)
                .offset(x: slideOffset)
                .animation(DS.motion(DS.continuityCapsule, reduce: reduceMotion), value: tab)
                .zIndex(active ? 1 : 0)
                .allowsHitTesting(active)
                .accessibilityHidden(!active)
        }
    }
}

#if compiler(>=6.2)
@available(iOS 26.0, *)
private struct NativeLiquidTabAccessoryModifier: ViewModifier {
    let isEnabled: Bool
    let showNovelMini: Bool
    let musicPlayerNS: Namespace.ID

    @ViewBuilder
    func body(content: Content) -> some View {
        if #available(iOS 26.1, *) {
            content.tabViewBottomAccessory(isEnabled: isEnabled) {
                accessoryContent
            }
        } else if isEnabled {
            content.tabViewBottomAccessory {
                accessoryContent
            }
        } else {
            content
        }
    }

    @ViewBuilder
    private var accessoryContent: some View {
        if showNovelMini {
            NovelAudioMiniPlayerBar(embeddedInTabAccessory: true)
        } else {
            MusicMiniPlayerBar(playerNS: musicPlayerNS, embeddedInTabAccessory: true)
        }
    }
}
#endif

private struct UnclippedOrRoundedShape: Shape {
    var radius: CGFloat
    var animatableData: CGFloat {
        get { radius }
        set { radius = newValue }
    }
    func path(in rect: CGRect) -> Path {
        if radius > 0.5 {
            return RoundedRectangle(cornerRadius: radius, style: .continuous).path(in: rect)
        }
        return Path(rect.insetBy(dx: -10000, dy: -10000))
    }
}

private struct Stack<V: View>: View {
    @Environment(\.colorScheme) private var colorScheme
    @Binding var path: NavigationPath
    var isActive: Bool = true
    var hideSystemTabBar: Bool = true
    var reserveBottomBar: Bool = true
    var leadingRail: CGFloat = 0
    var scrollTopTick: Int = 0
    var onAtRootChange: (Bool) -> Void = { _ in }
    @ViewBuilder var content: V
    @Namespace private var ns
    var body: some View {
        NavigationStack(path: $path) {
            content
                .environment(\.railLeadingInset, leadingRail)
                .padding(.leading, leadingRail)
                .toolbar(hideSystemTabBar ? .hidden : .automatic, for: .tabBar)
                .toolbarColorScheme(colorScheme, for: .navigationBar)
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    if reserveBottomBar {
                        Color.clear.frame(height: GlassTabBar.clearance)
                    }
                }
                .background(
                    NavRootLifecycleObserver(
                        isActive: isActive,
                        pathIsEmpty: path.isEmpty,
                        scrollTopTick: scrollTopTick,
                        onAtRootChange: onAtRootChange,
                        onHealStalePath: {
                            if !path.isEmpty { path = NavigationPath() }
                        }
                    )
                    .frame(width: 0, height: 0)
                    .allowsHitTesting(false)
                )
                .routes()
        }.environment(\.zoomNS, ns)
    }
}

/// Observes the root view controller inside each tab's `NavigationStack` without touching
/// `UINavigationController.delegate`. Keeps `atRoot` synchronized with UIKit's real stack depth
/// and heals stale `NavigationPath` desyncs after interactive swipe-backs or zoom dismissals.
private struct NavRootLifecycleObserver: UIViewControllerRepresentable {
    let isActive: Bool
    let pathIsEmpty: Bool
    let scrollTopTick: Int
    let onAtRootChange: (Bool) -> Void
    let onHealStalePath: () -> Void

    func makeUIViewController(context: Context) -> ObserverVC {
        let vc = ObserverVC()
        vc.pathIsEmpty = pathIsEmpty
        vc.lastScrollTopTick = scrollTopTick
        vc.onAtRootChange = onAtRootChange
        vc.onHealStalePath = onHealStalePath
        return vc
    }

    func updateUIViewController(_ vc: ObserverVC, context: Context) {
        let becameActive = !vc.wasActive && isActive
        let shouldScrollTop = isActive && scrollTopTick != vc.lastScrollTopTick
        vc.wasActive = isActive
        vc.pathIsEmpty = pathIsEmpty
        vc.lastScrollTopTick = scrollTopTick
        vc.onAtRootChange = onAtRootChange
        vc.onHealStalePath = onHealStalePath
        if becameActive || (isActive && !pathIsEmpty) {
            DispatchQueue.main.async { [weak vc] in
                vc?.syncDepth(allowHeal: becameActive)
            }
        }
        if shouldScrollTop {
            DispatchQueue.main.async { [weak vc] in
                vc?.scrollPrimaryContentToTop()
            }
        }
    }

    final class ObserverVC: UIViewController {
        var wasActive = false
        var pathIsEmpty = true
        var lastScrollTopTick = 0
        var onAtRootChange: ((Bool) -> Void)?
        var onHealStalePath: (() -> Void)?
        private var fgObserver: NSObjectProtocol?

        /// Finds the primary visible vertical `UIScrollView` inside the active root tab and scrolls it to top.
        /// Works uniformly across all root tabs (Home paged sources, Category, Music, Novel, TVBox, Profile, Search)
        /// without triggering data reloads or interrupting media playback (#122).
        func scrollPrimaryContentToTop() {
            guard let rootView = navigationController?.topViewController?.view ?? parent?.view,
                  let window = rootView.window else { return }
            let screenBounds = window.bounds
            var best: (scrollView: UIScrollView, score: CGFloat)?

            func inspect(_ view: UIView) {
                guard !view.isHidden, view.alpha > 0.01 else { return }
                if let sv = view as? UIScrollView, sv.isScrollEnabled {
                    let frameInWin = sv.convert(sv.bounds, to: window)
                    let visible = frameInWin.intersection(screenBounds)
                    let topY = -sv.adjustedContentInset.top
                    let verticallyScrollable = sv.contentSize.height > sv.bounds.height + 1 || sv.contentOffset.y > topY + 1
                    let notPureHorizontal = !(sv.contentSize.width > sv.bounds.width + 20 && sv.contentSize.height <= sv.bounds.height + 1)
                    if visible.width >= 120 && visible.height >= 160 && verticallyScrollable && notPureHorizontal {
                        let area = visible.width * visible.height
                        // Prefer the deepest/most visible vertical scroll view (e.g. active page inside HomeView's horizontal pager).
                        let offsetBonus: CGFloat = sv.contentOffset.y > topY + 1 ? 10_000_000 : 0
                        let score = area + offsetBonus
                        if best == nil || score >= best!.score {
                            best = (sv, score)
                        }
                    }
                }
                for sub in view.subviews {
                    inspect(sub)
                }
            }

            inspect(rootView)
            if let sv = best?.scrollView {
                let topY = -sv.adjustedContentInset.top
                if sv.contentOffset.y > topY + 1 {
                    sv.setContentOffset(CGPoint(x: sv.contentOffset.x, y: topY), animated: true)
                }
            }
        }

        override func viewDidLoad() {
            super.viewDidLoad()
            view.isHidden = true
            view.isUserInteractionEnabled = false
            fgObserver = NotificationCenter.default.addObserver(
                forName: UIApplication.didBecomeActiveNotification,
                object: nil,
                queue: .main
            ) { [weak self] _ in
                self?.syncDepth(allowHeal: true)
            }
        }

        deinit {
            if let fgObserver { NotificationCenter.default.removeObserver(fgObserver) }
        }

        private func applyNativeTabBarHidden(_ hidden: Bool, animated: Bool) {
            if #available(iOS 18.0, *) {
                guard let tbc = tabBarController, tbc.isTabBarHidden != hidden else { return }
                tbc.setTabBarHidden(hidden, animated: animated)
            }
        }

        override func viewWillAppear(_ animated: Bool) {
            super.viewWillAppear(animated)
            let isReturningToRoot = (navigationController?.viewControllers.count ?? 1) <= 1
            if let coord = navigationController?.transitionCoordinator {
                if !coord.isInteractive && isReturningToRoot {
                    // Non-interactive pop (back button): reveal native tab bar immediately alongside the pop animation.
                    applyNativeTabBarHidden(false, animated: animated)
                    onAtRootChange?(true)
                } else if coord.isInteractive {
                    // Interactive swipe-back: reveal the instant the user commits the pop gesture.
                    coord.notifyWhenInteractionChanges { [weak self] ctx in
                        if !ctx.isCancelled {
                            let atRootNow = (self?.navigationController?.viewControllers.count ?? 1) <= 1
                            if atRootNow {
                                self?.applyNativeTabBarHidden(false, animated: true)
                                self?.onAtRootChange?(true)
                            }
                        }
                    }
                }
                coord.animate(alongsideTransition: nil) { [weak self] ctx in
                    // Extract `isCancelled` synchronously: UIKit's `_UIViewControllerTransitionCoordinator`
                    // holds an unretained `_mainContext` that is deallocated once the completion returns,
                    // so capturing `ctx` into `DispatchQueue.main.async` crashes with SIGSEGV in objc_msgSend.
                    let allowHeal = !ctx.isCancelled
                    DispatchQueue.main.async {
                        self?.syncDepth(allowHeal: allowHeal)
                    }
                }
            } else {
                if isReturningToRoot {
                    applyNativeTabBarHidden(false, animated: animated)
                    onAtRootChange?(true)
                }
                DispatchQueue.main.async { [weak self] in
                    self?.syncDepth(allowHeal: false)
                }
            }
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            DispatchQueue.main.async { [weak self] in
                self?.syncDepth(allowHeal: true)
            }
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            let count = navigationController?.viewControllers.count ?? 1
            if count > 1 {
                applyNativeTabBarHidden(true, animated: animated)
                DispatchQueue.main.async { [weak self] in
                    self?.syncDepth(allowHeal: false)
                }
            }
        }

        override func viewDidDisappear(_ animated: Bool) {
            super.viewDidDisappear(animated)
            DispatchQueue.main.async { [weak self] in
                self?.syncDepth(allowHeal: false)
            }
        }

        func syncDepth(allowHeal: Bool) {
            guard let nav = navigationController else { return }
            let count = nav.viewControllers.count
            let hasTransition = nav.transitionCoordinator != nil
            let atRootNow = count <= 1
            if !hasTransition {
                applyNativeTabBarHidden(!atRootNow, animated: false)
            }
            onAtRootChange?(atRootNow)
            if allowHeal && RootTabNavVisibility.shouldHealStalePath(
                navStackCount: count,
                pathIsEmpty: pathIsEmpty,
                hasActiveTransition: hasTransition
            ) {
                onHealStalePath?()
            }
        }
    }
}

struct GlassTabBar: View {
    static let clearance: CGFloat = 72
    @Binding var selection: Int
    let items: [RootTabView.TabItem]
    var searchTag: Int? = nil
    var onReselect: (Int) -> Void = { _ in }
    @Namespace private var ns
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.appVisualTheme) private var visualTheme
    @State private var capsuleStretching = false
    @State private var stretchToken = 0

    private var barContent: some View {
        HStack(spacing: 10) {
            HStack(spacing: 2) {
                ForEach(items) { item in
                    NavBarItem(
                        id: item.id,
                        title: item.title,
                        symbol: item.symbol,
                        on: item.id == selection,
                        height: 50,
                        ns: ns,
                        stretching: capsuleStretching,
                        vertical: false
                    ) { pick(item.id) }
                        .accessibilityIdentifier("tab.\(item.id)")
                }
            }
            .padding(.horizontal, 6)
            .padding(.vertical, 5)
            .ymDockSurface(Capsule(style: .continuous))
            .animation(DS.geometryMotion(DS.continuityCapsule, reduce: reduceMotion), value: selection)

            if let searchTag {
                NavSearchButton(on: selection == searchTag, size: 60) { pick(searchTag) }
            }
        }
    }

    var body: some View {
        Group {
            if visualTheme == .liquidGlass {
                LiquidGlassGroup(spacing: 10) { barContent }
            } else {
                barContent
            }
        }
        .frame(maxWidth: 440)
        .padding(.horizontal, 16)
        .padding(.bottom, -6)
    }

    private func pick(_ i: Int) {
        if i == selection {
            onReselect(i)
        } else {
            withAnimation(DS.motion(DS.continuityCapsule, reduce: reduceMotion)) {
                selection = i
            }
            triggerCapsuleStretch()
        }
    }

    private func triggerCapsuleStretch() {
        guard !reduceMotion else { return }
        stretchToken &+= 1
        let token = stretchToken
        withAnimation(.easeOut(duration: 0.14)) { capsuleStretching = true }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.14) {
            guard stretchToken == token else { return }
            withAnimation(DS.continuityCapsule) { capsuleStretching = false }
        }
    }
}

/// One destination of the Yimeng-faithful tab bar / rail: hand-drawn double-pass crayon glyph + sliding obsidian/cream pill.
private struct NavBarItem: View {
    let id: Int
    let title: String
    let symbol: String
    let on: Bool
    let height: CGFloat
    let ns: Namespace.ID
    var stretching: Bool = false
    var vertical: Bool = false
    let action: () -> Void
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.appVisualTheme) private var visualTheme

    var body: some View {
        Button(action: action) {
            VStack(spacing: 3) {
                if let glyph = YMTabGlyph(rawValue: id) {
                    YMTabIcon(glyph: glyph, size: 21, active: on)
                } else {
                    Image(systemName: symbol)
                        .font(.system(size: 17, weight: on ? .semibold : .regular))
                        .frame(height: 21)
                }
                Text(title).font(.system(size: 10, weight: on ? .bold : .medium))
            }
            .foregroundStyle(on ? YMTheme.accent(scheme) : YMTheme.fg(scheme).opacity(0.72))
            .frame(maxWidth: .infinity).frame(height: height)
            .background {
                if on {
                    let stretchX: CGFloat = (stretching && !reduceMotion) ? (vertical ? 0.85 : 1.15) : 1.0
                    let stretchY: CGFloat = (stretching && !reduceMotion) ? (vertical ? 1.15 : 0.85) : 1.0
                    let pill = Capsule(style: .continuous)
                        .fill(
                            visualTheme == .liquidGlass
                                ? (scheme == .dark ? Color.white.opacity(0.14) : Color.black.opacity(0.08))
                                : (scheme == .dark ? Color.white.opacity(0.11) : Color.black.opacity(0.07))
                        )
                    if reduceMotion {
                        pill.transaction { $0.animation = nil }
                    } else {
                        pill
                            .scaleEffect(x: stretchX, y: stretchY)
                            .matchedGeometryEffect(id: "pill", in: ns)
                    }
                }
            }
            .contentShape(Capsule())
        }
        .buttonStyle(PressScale(scale: 0.94))
        .accessibilityLabel(title)
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

private struct NavSearchButton: View {
    let on: Bool
    let size: CGFloat
    var accessibilityID: String = "tab.search"
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            YMTabIcon(glyph: .search, size: 20, active: on)
                .frame(width: size, height: size)
                .ymDockSurface(Circle())
                .contentShape(Circle())
        }
        .buttonStyle(PressScale(scale: 0.94))
        .accessibilityLabel("搜索")
        .accessibilityIdentifier(accessibilityID)
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

/// Vertical floating 72pt Yimeng-styled navigation rail for Expanded iPad / Stage Manager widths (>= 840pt).
struct GlassNavigationRail: View {
    @Binding var selection: Int
    let items: [RootTabView.TabItem]
    var searchTag: Int? = nil
    var onReselect: (Int) -> Void = { _ in }
    @Namespace private var ns
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.appVisualTheme) private var visualTheme
    @State private var capsuleStretching = false
    @State private var stretchToken = 0

    private var railContent: some View {
        VStack(spacing: 12) {
            if let searchTag {
                NavSearchButton(on: selection == searchTag, size: 48, accessibilityID: "home.search") { pick(searchTag) }
            }
            Spacer(minLength: 8)
            VStack(spacing: 6) {
                ForEach(items) { item in
                    NavBarItem(
                        id: item.id,
                        title: item.title,
                        symbol: item.symbol,
                        on: item.id == selection,
                        height: 52,
                        ns: ns,
                        stretching: capsuleStretching,
                        vertical: true
                    ) { pick(item.id) }
                        .accessibilityIdentifier("tab.\(item.id)")
                }
            }
            .frame(width: 56)
            .padding(.vertical, 6)
            .padding(.horizontal, 4)
            .ymDockSurface(RoundedRectangle(cornerRadius: 30, style: .continuous))
            .animation(DS.geometryMotion(DS.continuityCapsule, reduce: reduceMotion), value: selection)
            Spacer(minLength: 8)
            if searchTag != nil {
                Color.clear.frame(height: 48)
            }
        }
    }

    var body: some View {
        Group {
            if visualTheme == .liquidGlass {
                LiquidGlassGroup(spacing: 12) { railContent }
            } else {
                railContent
            }
        }
        .padding(.leading, 12)
        .padding(.trailing, 4)
        .frame(width: 72, alignment: .leading)
        .padding(.vertical, 14)
    }

    private func pick(_ i: Int) {
        if i == selection {
            onReselect(i)
        } else {
            withAnimation(DS.motion(DS.continuityCapsule, reduce: reduceMotion)) {
                selection = i
            }
            triggerCapsuleStretch()
        }
    }

    private func triggerCapsuleStretch() {
        guard !reduceMotion else { return }
        stretchToken &+= 1
        let token = stretchToken
        withAnimation(.easeOut(duration: 0.14)) { capsuleStretching = true }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.14) {
            guard stretchToken == token else { return }
            withAnimation(DS.continuityCapsule) { capsuleStretching = false }
        }
    }
}
