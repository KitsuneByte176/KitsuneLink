import 'package:flutter/material.dart';

void main() => runApp(const KitsuneLinkApp());

class KitsuneLinkApp extends StatelessWidget {
  const KitsuneLinkApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'KitsuneLink',
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: const Color(0xFF356AE6)),
        useMaterial3: true,
      ),
      home: const MobileHomePage(),
    );
  }
}

class MobileHomePage extends StatelessWidget {
  const MobileHomePage({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('KitsuneLink')),
      body: Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 440),
          child: const Padding(
            padding: EdgeInsets.all(24),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Icon(Icons.devices_other, size: 48),
                SizedBox(height: 20),
                Text('Your devices', style: TextStyle(fontSize: 24, fontWeight: FontWeight.w600)),
                SizedBox(height: 8),
                Text('The native mobile client foundation is installed. Device discovery and secure pairing are not enabled until the LTF2 interoperability implementation and tests are complete.'),
                SizedBox(height: 16),
                Text('For now, use the existing KitsuneLink mobile-browser interface to connect to your desktop.'),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
