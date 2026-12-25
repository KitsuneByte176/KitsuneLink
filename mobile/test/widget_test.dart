import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/main.dart';

void main() {
  testWidgets('KitsuneLink mobile shell renders its product name', (tester) async {
    await tester.pumpWidget(const KitsuneLinkApp());
    expect(find.text('KitsuneLink'), findsOneWidget);
  });
}
