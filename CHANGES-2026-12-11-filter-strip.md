# 找剧筛选悬浮条修复（2026-12-11）

基线 a1fbf1c（v1.0.21 合并版），只改 `CategoryScreen.kt` 并新增一个单元测试，未 commit，未碰 STV。

## 用户报告
筛选找片下滑后上方悬浮窗，点「全部剧集」和「展开」都没有唤出筛选框，还会闪退；展开按钮要靠右对齐。

## 证实的旧行为
- 「全部剧集」文字根本不可点；只有「展开」可点，且动作是 `grid.animateScrollToItem(0)` 长距离动画滚回顶部，不是唤出筛选框。动画穿过整页时每帧都要重组/记录玻璃 backdrop 网格，分页请求也可能在途中落位，体感就是点了没反应或卡住。
- 「展开」不靠右：文字 `weight(1f, fill=false)` 与 `Spacer(weight(1f))` 平分剩余宽度。
- 网格 `count` 是组合时捕获的 `items.size`，key/内容却现读可变 `items[it]`：分页追加或清空重加载与组合/布局交错时，count 与列表可对不上（越界路径）；重复/空 `seriesId` 还会撞 Lazy key（Compose 对重复 key 直接抛异常），且海报 key 未与 tabs/panel/footer 等固定 key 做命名空间隔离。

## 闪退原因：证实 vs 推测
没有 logcat，不能证明唯一原因。代码里能证实存在、且已修掉的崩溃路径是上面的 count/可变列表不一致与重复 Lazy key；长距离 `animateScrollToItem(0)` 穿过液态玻璃网格（backdrop RenderNode 每帧记录）是已知重负载路径，HyperOS 上原生渲染崩溃/卡死属于推测，未证实。round6 主分类滑块与 panelStale 本身未发现崩溃路径：SegmentedTabs 对空/未选中做了 coerce，SlidingChipRow 测量为空时不画 thumb，stale 时子分类不挂载。

## 改动
1. 悬浮条整条可点（全部剧集文字、空白、展开按钮同一 clickable），点击唤出底部弹层 `GlassBottomSheet`，里面复用顶部同一份 `FilterPanel`：主分类滑块、子分类原样式、已选/移除/重置/重试一致。顶部原面板保留；两份同时挂载只共享 `selected`，滑块/横滑测量各自 remember，无冲突。
2. 弹层独立于 `collapsed`：选筛选清空结果重加载、网格收缩也不会把弹层关掉，可连续选；切主分类时弹层内滑块照样滑动、子分类区换骨架。关闭方式：完成、点弹层外、返回键、下滑。改过筛选关闭后瞬时 `scrollToItem(0)` 回顶部看新结果（不再长距离动画）；没改则留在原滚动位置。
3. 「展开」靠右：文字 `weight(1f)` 占满并省略号截断，数量徽标保留，按钮贴右。
4. 网格改用只读快照 `categoryShownItems()`（按 seriesId 去重保序），count/key/内容同源，key 加 `poster:`/`rank:` 前缀。榜单网格同样受益。

## 测试与构建
- 新增 `CategoryShownItemsTest` 2 个（重复/空 id 不撞 key、快照与后续清空无关）。
- app 全量 127 个单元测试通过。
- APK 核对见交付汇报。无真机/emulator 验证：弹层观感、连续选筛选、切主分类滑块、闪退是否消失都需真机确认；若再闪退请给 logcat 的 FATAL EXCEPTION 段。
