import 'package:material_ui/material_ui.dart';

class DesktopResourcePage extends StatelessWidget {
  final Widget child;
  const DesktopResourcePage({super.key, required this.child});

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(72, 50, 0, 0),
      child: child,
    );
  }
}
