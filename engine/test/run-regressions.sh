#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/kitsunelink-regression.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
javac --release 17 -d "$OUT" $(find "$ROOT/engine/src" -name '*.java')
javac --release 17 -cp "$OUT" -d "$OUT" $(find "$ROOT/engine/test" -name '*.java')
for test in \
  PathSafeRegression \
  lt.features.IncomingConflictRegression \
  lt.features.PathSafeSymlinkRegression \
  lt.features.TransferResumeRegression \
  lt.features.TransferResumePersistenceRegression \
  lt.features.ReceiveOrganizationRegression \
  lt.features.DuplicateDetectionRegression \
  lt.features.ReleaseUpdateRegression \
  lt.features.SharingPaginationRegression \
  lt.features.SendQueueRegression \
  lt.features.TransferProtocolLimitsRegression \
  lt.features.FolderPullPersistenceRegression \
  lt.features.TransferEndToEndRegression \
  EngineShutdownRegression \
  StartupFailurePolicyRegression \
  RuntimeDiagnosticsHistoryRegression \
  lt.MainHomeRegression \
  lt.ConfigRecoveryRegression \
  lt.ConfigUpgradeRegression \
  DeviceProfileRegression \
  NetworkToolsRegression \
  DeviceIdentityRegression \
  lt.OneTimePairingCodeRegression \
  PeerPermissionRegression \
  ShareAllowlistRegression \
  lt.BandwidthScheduleRegression \
  lt.WakeOnLanRegression \
  lt.UiLinkRegression \
  lt.ContextMenuRegression \
  lt.features.PhoneFeatureRegression \
  lt.net.SecureChannelOneTimePairingRegression \
  lt.net.StunClientRegression \
  lt.net.StunCandidateGathererRegression \
  lt.net.PeerCandidateRegression \
  lt.net.UdpPathProbeRegression \
  lt.net.SignedPeerAnnouncementRegression \
  lt.net.RelayServerRegression \
  lt.net.RendezvousServerRegression \
  lt.net.NetworkInvitationRegression \
  lt.features.SyncEndToEndRegression; do
  echo "==> $test"
  java -cp "$OUT" "$test"
done
