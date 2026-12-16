import SwiftUI

// Liquid Glass, in one place.
//
// iOS 26+: the system material (`glassEffect` / `GlassEffectContainer` / `.buttonStyle(.glass)`): real lensing,
// specular highlights, touch response and morphing. Nothing is painted underneath it.
// iOS 16–25: one material fallback with the same shapes and paddings, so layouts are identical on every system.
//
// Rules (Apple HIG, "Liquid Glass"):
//  · glass is for the control layer floating over content (bars, buttons, panels), never for list rows or cards;
//  · never stack glass on glass: put neighbours in one `LiquidGlassGroup` instead, and mark sheets / panels with
//    `onGlassSurface()` so the controls inside draw plain fills;
//  · tint only for the primary action / the selected state.

enum LiquidGlassTone: Equatable {
    case regular
    /// More transparent: controls floating over video or artwork.
    case clear
    /// Panels with text over moving video: a touch denser so content stays readable.
    case panel
    case tinted(Color)
}

extension View {
    /// Liquid Glass behind this view, clipped to `shape`.
    /// `interactive`: the material reacts to touch (buttons, chips, sliders).
    /// `onMedia`: this floats over video / artwork, so the fallback stays dark in both colour schemes.
    @ViewBuilder
    func liquidGlass<S: Shape>(_ shape: S, tone: LiquidGlassTone = .regular, interactive: Bool = false, onMedia: Bool = false) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) {
            self.glassEffect(LiquidGlassTone.system(tone, interactive: interactive, onMedia: onMedia), in: shape)
        } else {
            self.modifier(LiquidGlassFallback(shape: shape, tone: tone, onMedia: onMedia))
        }
        #else
        self.modifier(LiquidGlassFallback(shape: shape, tone: tone, onMedia: onMedia))
        #endif
    }

    func liquidGlass(corner: CGFloat, tone: LiquidGlassTone = .regular, interactive: Bool = false, onMedia: Bool = false) -> some View {
        liquidGlass(RoundedRectangle(cornerRadius: corner, style: .continuous), tone: tone, interactive: interactive, onMedia: onMedia)
    }

    func liquidGlassCapsule(tone: LiquidGlassTone = .regular, interactive: Bool = false, onMedia: Bool = false) -> some View {
        liquidGlass(Capsule(style: .continuous), tone: tone, interactive: interactive, onMedia: onMedia)
    }

    /// Identity for glass that morphs between states inside a `LiquidGlassGroup`.
    @ViewBuilder
    func liquidGlassID<ID: Hashable & Sendable>(_ id: ID, in ns: Namespace.ID) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) { self.glassEffectID(id, in: ns) } else { self.matchedGeometryEffect(id: id, in: ns) }
        #else
        self.matchedGeometryEffect(id: id, in: ns)
        #endif
    }

    /// Merge this glass shape with its siblings carrying the same id into a single surface.
    @ViewBuilder
    func liquidGlassUnion<ID: Hashable & Sendable>(_ id: ID, in ns: Namespace.ID) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) { self.glassEffectUnion(id: id, namespace: ns) } else { self }
        #else
        self
        #endif
    }

    /// Sheet chrome: on iOS 26 in Liquid Glass theme, partial-height sheets use native Liquid Glass;
    /// in Doodle theme or earlier systems, sheets get the app's sheet colour.
    @ViewBuilder
    func liquidSheetBackground() -> some View {
        self.modifier(LiquidSheetBackgroundModifier())
    }

    /// Soft system edge effect where scrolling content passes under floating glass.
    @ViewBuilder
    func liquidScrollEdge() -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) { self.scrollEdgeEffectStyle(.soft, for: .all) } else { self }
        #else
        self
        #endif
    }

    /// Artwork behind floating bars: iOS 26 mirrors and blurs it into the safe areas around it.
    @ViewBuilder
    func liquidBackgroundExtension() -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) { self.backgroundExtensionEffect() } else { self }
        #else
        self
        #endif
    }

    /// How glass inside a `LiquidGlassGroup` appears / disappears when it has no partner to morph into.
    @ViewBuilder
    func liquidGlassMaterialize() -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) { self.glassEffectTransition(.materialize) } else { self.transition(.opacity.combined(with: .scale(scale: 0.92))) }
        #else
        self.transition(.opacity.combined(with: .scale(scale: 0.92)))
        #endif
    }

    /// Marks this subtree as sitting on a glass surface (sheet, dialog, floating panel): controls inside draw plain
    /// fills instead of their own glass, so glass never stacks on glass.
    func onGlassSurface(_ on: Bool = true) -> some View { environment(\.onGlass, on) }

    /// Top header bar for scrolling pages: crisp solid background (no foggy blur gradient edge)
    /// that smoothly slides upward on scroll-down and slides back on scroll-up when `collapsible` is true.
    @ViewBuilder
    func liquidTopBar<Bar: View>(collapsible: Bool = true, @ViewBuilder _ bar: () -> Bar) -> some View {
        if collapsible {
            modifier(CollapsibleTopBarModifier(collapsible: true, bar: bar()))
        } else {
            self.safeAreaInset(edge: .top, spacing: 0) {
                bar().background { LiquidEdgeFade(edge: .top, visible: true, alwaysSolid: true) }
            }
        }
    }

    /// Floating footer (action bar) of a scrolling page.
    @ViewBuilder
    func liquidBottomBar<Bar: View>(@ViewBuilder _ bar: () -> Bar) -> some View {
        self.safeAreaInset(edge: .bottom, spacing: 0) { bar().background { LiquidEdgeFade(edge: .bottom) } }
    }
}

private struct OnGlassKey: EnvironmentKey { static let defaultValue = false }
extension EnvironmentValues {
    /// True inside a glass surface: see `onGlassSurface()`.
    var onGlass: Bool {
        get { self[OnGlassKey.self] }
        set { self[OnGlassKey.self] = newValue }
    }
}

#if compiler(>=6.2)
extension LiquidGlassTone {
    @available(iOS 26.0, *)
    static func system(_ tone: LiquidGlassTone, interactive: Bool, onMedia: Bool) -> Glass {
        let base: Glass
        switch tone {
        case .regular: base = .regular
        // Clear glass does not adapt: over a bright picture its white icons need the dimming the HIG asks for.
        case .clear: base = onMedia ? .clear.tint(Color.black.opacity(0.34)) : .clear
        case .panel: base = .regular.tint(Color.black.opacity(0.28))
        case .tinted(let c): base = .regular.tint(c)
        }
        return interactive ? base.interactive() : base
    }
}
#endif

/// Pre-iOS 26 look. One material, one tint, one rim: shared by every surface so nothing is hand-rolled per screen.
private struct LiquidGlassFallback<S: Shape>: ViewModifier {
    let shape: S
    let tone: LiquidGlassTone
    let onMedia: Bool
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    private var dark: Bool { onMedia || scheme == .dark }

    func body(content: Content) -> some View {
        content
            .background {
                ZStack {
                    if reduceTransparency {
                        shape.fill(dark ? Color(white: 0.13) : Color(white: 0.97))
                    } else {
                        shape.fill(tone == .panel ? Material.regularMaterial : Material.ultraThinMaterial).environment(\.colorScheme, dark ? .dark : .light)
                        shape.fill(wash)
                        // Subtle top specular sheen so pre-iOS 26 glass reads luminous instead of flat frosted.
                        shape.fill(
                            LinearGradient(
                                colors: [Color.white.opacity(dark ? 0.14 : 0.42), Color.white.opacity(0.0)],
                                startPoint: .top,
                                endPoint: .center
                            )
                        )
                    }
                }
            }
            .overlay {
                shape.stroke(
                    LinearGradient(colors: [.white.opacity(dark ? 0.34 : 0.85), .white.opacity(dark ? 0.08 : 0.22), .white.opacity(dark ? 0.18 : 0.50)],
                                   startPoint: .topLeading, endPoint: .bottomTrailing),
                    lineWidth: 0.75)
                .allowsHitTesting(false)
            }
            .clipShape(shape)
    }

    private var wash: Color {
        switch tone {
        // Light: translucent enough to show depth while keeping labels readable over covers.
        case .regular: return dark ? Color.white.opacity(0.06) : Color.white.opacity(0.36)
        case .panel: return dark ? Color.black.opacity(0.34) : Color.white.opacity(0.40)
        case .clear: return onMedia ? Color.black.opacity(0.24) : (dark ? Color.black.opacity(0.10) : Color.white.opacity(0.10))
        case .tinted(let c): return c.opacity(0.85)
        }
    }
}

/// Clean solid bar backing with a crisp hairline edge (no foggy blur overhang).
/// Set `alwaysSolid: true` for fixed top bars so fast scrolling never flashes transparent behind the bar;
/// keep `alwaysSolid: false` for immersive hero headers (e.g. detail pages) where the cover bleeds to the top edge.
struct LiquidEdgeFade: View {
    var edge: VerticalEdge = .top
    var visible = true
    var alwaysSolid = false
    var overhang: CGFloat = 0

    var body: some View {
        STVTheme.bg
            .overlay(alignment: edge == .top ? .bottom : .top) {
                Hairline()
                    .opacity(visible ? 1 : 0)
                    .animation(.easeOut(duration: 0.18), value: visible)
            }
            .ignoresSafeArea(edges: edge == .top ? .top : .bottom)
            .opacity((alwaysSolid || visible) ? 1 : 0)
            .animation(.easeOut(duration: 0.18), value: visible)
            .allowsHitTesting(false)
    }
}

/// Pure scroll-delta accumulator for smooth, jitter-free top bar collapsing (`0` = expanded, `1` = collapsed).
final class TopBarCollapseTracker {
    struct Update: Equatable {
        let progress: CGFloat
        let animated: Bool
    }

    private var lastY: CGFloat?
    private var lastTopInset: CGFloat?
    private var lastReported: CGFloat?
    private var upwardAccum: CGFloat = 0
    private(set) var progress: CGFloat = 0

    func reset() {
        lastY = nil
        lastTopInset = nil
        upwardAccum = 0
        progress = 0
        lastReported = 0
    }

    /// Synchronizes tracker state with SwiftUI's actual visual collapse progress so re-attaching a scroll view
    /// mid-page or expanding via an external Dock event never desyncs `progress` from SwiftUI state.
    func sync(progress current: CGFloat) {
        let clamped = min(max(current, 0), 1)
        progress = clamped
        lastReported = clamped
        lastY = nil
        lastTopInset = nil
        upwardAccum = 0
    }

    /// Updates collapse progress from a `UIScrollView`'s current offset; returns an `Update` when SwiftUI should change.
    func handleScroll(_ sv: UIScrollView, travel: CGFloat) -> Update? {
        let topInset = sv.adjustedContentInset.top
        let y = sv.contentOffset.y + topInset
        let maxY = max(0, sv.contentSize.height + sv.adjustedContentInset.bottom - sv.bounds.height + topInset)

        // Ignore programmatic inset changes (e.g. layout/safeArea updates) so they never feed back as scroll deltas.
        if let prevInset = lastTopInset, abs(topInset - prevInset) > 1 {
            lastTopInset = topInset
            lastY = y
            return nil
        }
        lastTopInset = topInset

        // Always expand cleanly near the top (including pull-to-refresh and programmatic scroll-to-top).
        if y <= 12 {
            lastY = y
            upwardAccum = 0
            progress = 0
            if lastReported == nil || abs((lastReported ?? 1) - 0) > 0.001 {
                lastReported = 0
                return Update(progress: 0, animated: true)
            }
            return nil
        }

        // Only react to genuine user scrolling / deceleration (never layout adjustments).
        guard sv.isTracking || sv.isDragging || sv.isDecelerating else {
            lastY = y
            return nil
        }

        // Ignore bottom rubber-band bounce so bouncing back doesn't flicker the header.
        if maxY > 40 && y >= maxY - 2 {
            lastY = y
            return nil
        }

        guard let prevY = lastY else {
            lastY = y
            return nil
        }
        let delta = y - prevY
        lastY = y
        guard abs(delta) > 0.5 else { return nil }

        let distance = max(travel, 72)
        if delta > 0 {
            upwardAccum = 0
            if y > 16 {
                progress = min(1, progress + delta / distance)
            }
            if progress >= 0.992 { progress = 1 }
            if lastReported == nil || abs(progress - (lastReported ?? -1)) > 0.008 || (progress == 1 && (lastReported ?? 0) < 1) {
                lastReported = progress
                return Update(progress: progress, animated: false)
            }
            return nil
        } else {
            upwardAccum += -delta
            // Match iOS 26/27 native TabBar expand responsiveness: once the user scrolls upward ~28pt,
            // smoothly snap the top header all the way back open so top & bottom stay in lockstep.
            if upwardAccum >= 28 && (progress > 0 || (lastReported ?? 0) > 0.001) {
                progress = 0
                lastReported = 0
                return Update(progress: 0, animated: true)
            }
            progress = max(0, progress + delta / (distance * 0.55))
            if progress <= 0.008 { progress = 0 }
            if lastReported == nil || abs(progress - (lastReported ?? -1)) > 0.008 || (progress == 0 && (lastReported ?? 1) > 0) {
                lastReported = progress
                return Update(progress: progress, animated: false)
            }
            return nil
        }
    }

    /// Snaps a half-open header cleanly to `0` or `1` once scrolling comes to rest.
    func settleIfNeeded(isUserInteracting: Bool) -> Update? {
        guard !isUserInteracting, progress > 0.01, progress < 0.99 else { return nil }
        let target: CGFloat = progress < 0.55 ? 0 : 1
        progress = target
        lastReported = target
        upwardAccum = 0
        return Update(progress: target, animated: true)
    }
}

/// Isolated observable collapse progress for top headers (`0` = expanded, `1` = collapsed).
/// Owned as `@StateObject` on the container and observed ONLY inside the header overlay wrapper so scroll-driven
/// progress updates never invalidate the outer page body or mounted feeds.
/// Tracks `externalResetToken` so scroll-emitted progress is never echoed back into `TopBarCollapseTracker.sync`.
@MainActor
final class TopBarCollapseState: ObservableObject {
    @Published private(set) var progress: CGFloat = 0
    private(set) var externalResetToken: Int = 0
    private var resetObservers: [ObjectIdentifier: (CGFloat) -> Void] = [:]

    func applyScrollProgress(_ next: CGFloat, animated: Bool) {
        let clamped = min(max(next, 0), 1)
        guard abs(clamped - progress) > 0.008 || (clamped == 0 && progress > 0) || (clamped == 1 && progress < 1) else {
            return
        }
        if animated {
            withAnimation(.easeOut(duration: 0.22)) { progress = clamped }
        } else {
            progress = clamped
        }
    }

    /// Explicit external reset (tab switch, source switch, dock expand, scroll-to-top, disable).
    func resetExternal(animated: Bool = true, duration: Double = 0.22) {
        externalResetToken &+= 1
        if progress > 0 {
            if animated {
                withAnimation(.easeOut(duration: duration)) { progress = 0 }
            } else {
                progress = 0
            }
        }
        for handler in resetObservers.values {
            handler(0)
        }
    }

    func registerResetObserver(_ owner: AnyObject, handler: @escaping (CGFloat) -> Void) {
        resetObservers[ObjectIdentifier(owner)] = handler
    }

    func unregisterResetObserver(_ owner: AnyObject) {
        unregisterResetObserver(id: ObjectIdentifier(owner))
    }

    func unregisterResetObserver(id: ObjectIdentifier) {
        resetObservers.removeValue(forKey: id)
    }
}

/// Lightweight UIKit observer that tracks the primary vertical `UIScrollView` inside a view subtree
/// and drives smooth top-bar collapse without modifying `safeAreaInset` height during scrolling.
private struct TopBarScrollCollapseObserver: UIViewRepresentable {
    let enabled: Bool
    let travel: CGFloat
    let collapseState: TopBarCollapseState

    func makeUIView(context: Context) -> ObserverView {
        let v = ObserverView()
        v.isUserInteractionEnabled = false
        v.backgroundColor = .clear
        return v
    }

    func updateUIView(_ view: ObserverView, context: Context) {
        view.configure(enabled: enabled, travel: travel, collapseState: collapseState)
    }

    final class ObserverView: UIView {
        private var enabled = true
        private var travel: CGFloat = 88
        private weak var collapseState: TopBarCollapseState?
        private var lastExternalResetToken: Int = -1
        private let tracker = TopBarCollapseTracker()
        private weak var observedScrollView: UIScrollView?
        private var offsetObs: NSKeyValueObservation?
        private var pendingItems: [DispatchWorkItem] = []
        private var settleWorkItem: DispatchWorkItem?

        func configure(enabled: Bool, travel: CGFloat, collapseState: TopBarCollapseState) {
            let wasEnabled = self.enabled
            self.enabled = enabled
            self.travel = max(travel, 56)
            if self.collapseState !== collapseState {
                self.collapseState?.unregisterResetObserver(self)
                self.collapseState = collapseState
                collapseState.registerResetObserver(self) { [weak self] target in
                    self?.tracker.sync(progress: target)
                    if let st = self?.collapseState {
                        self?.lastExternalResetToken = st.externalResetToken
                    }
                }
                lastExternalResetToken = collapseState.externalResetToken
                tracker.sync(progress: collapseState.progress)
            } else if lastExternalResetToken != collapseState.externalResetToken {
                lastExternalResetToken = collapseState.externalResetToken
                tracker.sync(progress: collapseState.progress)
            }
            if !enabled {
                detach()
                if wasEnabled || tracker.progress > 0.001 || collapseState.progress > 0.001 {
                    tracker.reset()
                    DispatchQueue.main.async { [weak collapseState] in
                        collapseState?.applyScrollProgress(0, animated: true)
                    }
                }
                return
            }
            if observedScrollView == nil || observedScrollView?.window == nil {
                scheduleAttach()
            }
        }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window != nil && enabled {
                if (collapseState?.progress ?? 0) > 0.001 || tracker.progress > 0.001 {
                    tracker.sync(progress: 0)
                    DispatchQueue.main.async { [weak self] in
                        self?.collapseState?.resetExternal(animated: true)
                    }
                }
                scheduleAttach()
            } else {
                detach()
            }
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            if enabled && (observedScrollView == nil || observedScrollView?.window == nil) {
                scheduleAttach()
            }
        }

        deinit {
            let stateRef = collapseState
            let ownerID = ObjectIdentifier(self)
            if let stateRef {
                Task { @MainActor in
                    stateRef.unregisterResetObserver(id: ownerID)
                }
            }
            detach()
        }

        private func cancelPending() {
            pendingItems.forEach { $0.cancel() }
            pendingItems.removeAll()
            settleWorkItem?.cancel()
            settleWorkItem = nil
        }

        private func detach() {
            cancelPending()
            offsetObs?.invalidate()
            offsetObs = nil
            observedScrollView = nil
        }

        private func scheduleSettle(for sv: UIScrollView) {
            settleWorkItem?.cancel()
            let item = DispatchWorkItem { [weak self, weak sv] in
                guard let self, self.enabled, let sv else { return }
                let active = sv.isTracking || sv.isDragging || sv.isDecelerating
                if let update = self.tracker.settleIfNeeded(isUserInteracting: active) {
                    self.collapseState?.applyScrollProgress(update.progress, animated: update.animated)
                }
            }
            settleWorkItem = item
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.14, execute: item)
        }

        private func scheduleAttach() {
            cancelPending()
            for delay in [0.0, 0.08, 0.25, 0.6] {
                let item = DispatchWorkItem { [weak self] in
                    guard let self, self.enabled else { return }
                    if self.attachToBestScrollView() {
                        self.cancelPending()
                    }
                }
                pendingItems.append(item)
                if delay == 0 {
                    DispatchQueue.main.async(execute: item)
                } else {
                    DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
                }
            }
        }

        private func attachToBestScrollView() -> Bool {
            guard let window, bounds.width >= 120, bounds.height >= 200 else { return false }
            let myFrame = convert(bounds, to: window)
            let visibleMe = myFrame.intersection(window.bounds)
            guard !visibleMe.isNull, visibleMe.width >= 120, visibleMe.height >= 200 else { return false }

            // Walk the responder chain to the nearest hosting UIViewController's root view so sibling
            // SwiftUI UIScrollViews are reliably discovered, while `visibleMe` constrains spatial matching.
            var searchRoot: UIView = self
            var responder: UIResponder? = self.next
            while let r = responder {
                if let vc = r as? UIViewController, let v = vc.view {
                    searchRoot = v
                    break
                }
                responder = r.next
            }
            if searchRoot === self {
                for _ in 0..<6 {
                    guard let sup = searchRoot.superview, !(sup is UIWindow) else { break }
                    searchRoot = sup
                }
            }

            var best: (sv: UIScrollView, score: Int, area: CGFloat)?
            func scan(_ v: UIView) {
                guard !v.isHidden, v.alpha > 0.01 else { return }
                if let sv = v as? UIScrollView, sv.isScrollEnabled, !self.isDescendant(of: sv) {
                    let isHorizontal = (sv.alwaysBounceHorizontal && !sv.alwaysBounceVertical)
                        || (sv.contentSize.width > sv.bounds.width + 20 && sv.contentSize.height <= sv.bounds.height + 2)
                        || (sv.isPagingEnabled && sv.contentSize.width > sv.bounds.width + 10)
                    if !isHorizontal {
                        let f = sv.convert(sv.bounds, to: window)
                        let ov = f.intersection(visibleMe)
                        if !ov.isNull, ov.width >= max(160, visibleMe.width * 0.6), ov.height >= max(200, visibleMe.height * 0.45) {
                            var sc = 0
                            if sv.alwaysBounceVertical && !sv.alwaysBounceHorizontal { sc += 4 }
                            if sv.contentSize.height > sv.bounds.height + 1 { sc += 2 }
                            let area = ov.width * ov.height
                            if best == nil || sc > best!.score || (sc == best!.score && area > best!.area) {
                                best = (sv, sc, area)
                            }
                        }
                    }
                }
                for sub in v.subviews { scan(sub) }
            }
            scan(searchRoot)
            guard let target = best?.sv else { return false }
            if observedScrollView === target, offsetObs != nil { return true }

            offsetObs?.invalidate()
            observedScrollView = target
            let y = target.contentOffset.y + target.adjustedContentInset.top
            if y <= 12 {
                tracker.sync(progress: 0)
                if (collapseState?.progress ?? 0) > 0.001 {
                    DispatchQueue.main.async { [weak self] in
                        self?.collapseState?.applyScrollProgress(0, animated: true)
                    }
                }
            } else {
                tracker.sync(progress: collapseState?.progress ?? 0)
            }
            offsetObs = target.observe(\.contentOffset, options: [.new]) { [weak self] sv, _ in
                guard let self, self.enabled else { return }
                if let update = self.tracker.handleScroll(sv, travel: self.travel) {
                    DispatchQueue.main.async { [weak self, weak sv] in
                        guard let self else { return }
                        self.collapseState?.applyScrollProgress(update.progress, animated: update.animated)
                        if let sv, update.progress > 0.01, update.progress < 0.99 {
                            self.scheduleSettle(for: sv)
                        } else {
                            self.settleWorkItem?.cancel()
                        }
                    }
                }
            }
            return true
        }
    }
}

private struct TopBarMetrics: Equatable {
    var height: CGFloat = 0
    var globalBottom: CGFloat = 0
}

private struct TopBarMetricsKey: PreferenceKey {
    static var defaultValue = TopBarMetrics()
    static func reduce(value: inout TopBarMetrics, nextValue: () -> TopBarMetrics) {
        let next = nextValue()
        if next.height > 0 { value = next }
    }
}

private struct CollapsibleTopBarOverlay<Bar: View>: View {
    let collapsible: Bool
    let travel: CGFloat
    @Binding var metrics: TopBarMetrics
    @ObservedObject var collapseState: TopBarCollapseState
    let bar: Bar

    var body: some View {
        let clamped = collapsible ? min(max(collapseState.progress, 0), 1) : 0
        bar
            .background {
                GeometryReader { g in
                    Color.clear.preference(
                        key: TopBarMetricsKey.self,
                        value: TopBarMetrics(
                            height: g.size.height,
                            globalBottom: max(g.frame(in: .global).maxY, g.size.height)
                        )
                    )
                }
            }
            .background { LiquidEdgeFade(edge: .top, visible: clamped < 0.98, alwaysSolid: true) }
            .offset(y: -travel * clamped)
            .opacity(clamped >= 0.99 ? 0 : 1)
            .allowsHitTesting(clamped < 0.85)
            .onPreferenceChange(TopBarMetricsKey.self) { m in
                // Only update resting metrics while uncollapsed so `.offset` never feeds back into `travel`.
                if clamped < 0.01 && (abs(m.height - metrics.height) > 0.5 || abs(m.globalBottom - metrics.globalBottom) > 1) {
                    metrics = m
                } else if metrics.height == 0 && m.height > 0 {
                    metrics = m
                }
            }
    }
}

private struct CollapsibleTopBarModifier<Bar: View>: ViewModifier {
    let collapsible: Bool
    let bar: Bar
    @State private var metrics = TopBarMetrics()
    @StateObject private var collapseState = TopBarCollapseState()

    func body(content: Content) -> some View {
        // Slide all the way past the physical top screen edge (including status bar / Dynamic Island)
        // so scrolled cards bleed edge-to-edge to the very top once collapsed.
        let travel = max(metrics.globalBottom, metrics.height + 56, 96)
        let base = content
            .safeAreaInset(edge: .top, spacing: 0) {
                // Keep a stable layout reservation so the ScrollView never jumps while the header visually collapses.
                Color.clear.frame(height: metrics.height > 0 ? metrics.height : nil)
            }
        Group {
            #if compiler(>=6.2)
            if #available(iOS 26.0, *), collapsible {
                base.scrollEdgeEffectHidden(true, for: .top)
            } else {
                base
            }
            #else
            base
            #endif
        }
            .background {
                if collapsible {
                    TopBarScrollCollapseObserver(enabled: collapsible, travel: travel, collapseState: collapseState)
                        .allowsHitTesting(false)
                }
            }
            .onReceive(NotificationCenter.default.publisher(for: .stvDockDidExpand)) { _ in
                if collapsible {
                    collapseState.resetExternal(animated: true, duration: 0.22)
                }
            }
            .overlay(alignment: .top) {
                CollapsibleTopBarOverlay(
                    collapsible: collapsible,
                    travel: travel,
                    metrics: $metrics,
                    collapseState: collapseState,
                    bar: bar
                )
            }
            .compatOnChange(of: collapsible) { on in
                if !on {
                    collapseState.resetExternal(animated: true, duration: 0.2)
                }
            }
    }
}

/// Groups neighbouring glass so the system renders (and morphs) it as one layer. Also the cheap way to draw
/// several glass controls: one container samples the backdrop once.
struct LiquidGlassGroup<Content: View>: View {
    var spacing: CGFloat? = nil
    @ViewBuilder var content: Content
    var body: some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) {
            GlassEffectContainer(spacing: spacing) { content }
        } else {
            content
        }
        #else
        content
        #endif
    }
}

/// Text / icon button on Liquid Glass. `prominent` = the one primary action of a screen.
struct LiquidGlassButtonStyle: ButtonStyle {
    var prominent = false
    var tint: Color = STVTheme.accent
    var onMedia = false
    var corner: CGFloat? = nil
    func makeBody(configuration: Configuration) -> some View {
        Body_(configuration: configuration, prominent: prominent, tint: tint, onMedia: onMedia, corner: corner)
    }

    private struct Body_: View {
        let configuration: Configuration
        let prominent: Bool
        let tint: Color
        let onMedia: Bool
        let corner: CGFloat?
        @Environment(\.isEnabled) private var enabled
        @Environment(\.onGlass) private var onGlass
        var body: some View {
            let tone: LiquidGlassTone = prominent ? .tinted(tint) : .regular
            let label = configuration.label
                .foregroundStyle(prominent ? STVTheme.onAccent : (onMedia ? Color.white : STVTheme.text))
                .contentShape(Rectangle())
            Group {
                if onGlass {
                    // Already on a glass surface: a plain fill, never a second layer of glass.
                    label.background(prominent ? tint : STVTheme.glass, in: RoundedRectangle(cornerRadius: corner ?? 100, style: .continuous))
                } else if let corner {
                    label.liquidGlass(corner: corner, tone: tone, interactive: true, onMedia: onMedia)
                } else {
                    label.liquidGlassCapsule(tone: tone, interactive: true, onMedia: onMedia)
                }
            }
            .scaleEffect(configuration.isPressed ? 0.97 : 1)
            .opacity(enabled ? 1 : 0.4)
            .animation(DS.press, value: configuration.isPressed)
        }
    }
}

private struct LiquidSheetBackgroundModifier: ViewModifier {
    @Environment(\.appVisualTheme) private var visualTheme
    @ViewBuilder
    func body(content: Content) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *), visualTheme == .liquidGlass {
            content
        } else {
            content.compatPresentationBackground(STVTheme.sheet)
        }
        #else
        content.compatPresentationBackground(STVTheme.sheet)
        #endif
    }
}

/// Ground of round icon buttons: native Liquid Glass in `.liquidGlass` theme,
/// refined smooth-rim translucent surface in `.doodle` theme (avoiding jagged dashes on small circles).
struct LiquidCircleGround: ViewModifier {
    var onGlass: Bool
    var onMedia = false
    var tone: LiquidGlassTone? = nil
    @Environment(\.appVisualTheme) private var visualTheme

    func body(content: Content) -> some View {
        if onGlass {
            content
                .background(Circle().fill(STVTheme.glass))
                .overlay(
                    Circle().strokeBorder(
                        STVTheme.hairline,
                        lineWidth: 0.8
                    )
                )
        } else if visualTheme == .liquidGlass {
            content.liquidGlass(Circle(), tone: tone ?? (onMedia ? .clear : .regular), interactive: true, onMedia: onMedia)
        } else {
            content.background(YMControlSurface(shape: Circle(), onMedia: onMedia, floating: true))
        }
    }
}

/// Round glass icon button (36 / 40 / 44 pt) for bars and floating controls; 44 pt hit area.
struct LiquidGlassIconButton: View {
    let systemName: String
    var label: String
    var size: CGFloat = 40
    var tint: Color? = nil
    var selected = false
    var onMedia = false
    let action: () -> Void
    @Environment(\.onGlass) private var onGlass

    var body: some View {
        Button(action: action) {
            Image(systemName: systemName)
                .font(.system(size: size * 0.42, weight: .semibold))
                .foregroundStyle(tint ?? (selected ? STVTheme.accent : (onMedia ? Color.white : STVTheme.text)))
                .frame(width: size, height: size)
                .modifier(LiquidCircleGround(onGlass: onGlass, onMedia: onMedia))
                .frame(width: max(44, size), height: max(44, size))
                .contentShape(Circle())
        }
        .buttonStyle(GlassPress())
        .accessibilityLabel(label)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}
