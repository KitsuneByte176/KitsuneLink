import 'dart:io';
import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/discovery/lan_discovery.dart';

void main() {
  group('desktop LAN announcement parsing', () {
    final source = InternetAddress('192.168.1.20');
    final now = DateTime.utc(2026, 1, 1);

    test('accepts a valid KitsuneLink announcement', () {
      final device = DiscoveredDevice.parse(
        '{"app":"LANTransfer","product":"KitsuneLink","v":1,'
        '"id":"desktop-1","name":"Office PC","platform":"Windows","port":45455}',
        source, now,
      );
      expect(device, isNotNull);
      expect(device!.id, 'desktop-1');
      expect(device.address, '192.168.1.20:45455');
      expect(device.platform, 'Windows');
    });

    test('rejects unrelated and malformed datagrams', () {
      expect(DiscoveredDevice.parse('{"app":"other"}', source, now), isNull);
      expect(DiscoveredDevice.parse('{broken', source, now), isNull);
    });

    test('rejects invalid ports', () {
      expect(
        DiscoveredDevice.parse(
          '{"app":"LANTransfer","product":"KitsuneLink","id":"x","name":"PC","port":70000}',
          source, now,
        ), isNull,
      );
    });
  });
}
