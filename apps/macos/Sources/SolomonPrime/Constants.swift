import Foundation

// Stable identifier used for both the macOS LaunchAgent label and Nix-managed defaults suite.
// nix-solomonprime writes app defaults into this suite to survive app bundle identifier churn.
let launchdLabel = "com.solomonprime.mac"
let gatewayLaunchdLabel = "com.solomonprime.gateway"
let onboardingVersionKey = "solomonprime.onboardingVersion"
let onboardingSeenKey = "solomonprime.onboardingSeen"
let currentOnboardingVersion = 7
let pauseDefaultsKey = "solomonprime.pauseEnabled"
let iconAnimationsEnabledKey = "solomonprime.iconAnimationsEnabled"
let swabbleEnabledKey = "solomonprime.swabbleEnabled"
let swabbleTriggersKey = "solomonprime.swabbleTriggers"
let voiceWakeTriggerChimeKey = "solomonprime.voiceWakeTriggerChime"
let voiceWakeSendChimeKey = "solomonprime.voiceWakeSendChime"
let showDockIconKey = "solomonprime.showDockIcon"
let defaultVoiceWakeTriggers = ["solomonprime"]
let voiceWakeMaxWords = 32
let voiceWakeMaxWordLength = 64
let voiceWakeMicKey = "solomonprime.voiceWakeMicID"
let voiceWakeMicNameKey = "solomonprime.voiceWakeMicName"
let voiceWakeLocaleKey = "solomonprime.voiceWakeLocaleID"
let voiceWakeAdditionalLocalesKey = "solomonprime.voiceWakeAdditionalLocaleIDs"
let voicePushToTalkEnabledKey = "solomonprime.voicePushToTalkEnabled"
let talkEnabledKey = "solomonprime.talkEnabled"
let iconOverrideKey = "solomonprime.iconOverride"
let connectionModeKey = "solomonprime.connectionMode"
let remoteTargetKey = "solomonprime.remoteTarget"
let remoteIdentityKey = "solomonprime.remoteIdentity"
let remoteProjectRootKey = "solomonprime.remoteProjectRoot"
let remoteCliPathKey = "solomonprime.remoteCliPath"
let canvasEnabledKey = "solomonprime.canvasEnabled"
let cameraEnabledKey = "solomonprime.cameraEnabled"
let systemRunPolicyKey = "solomonprime.systemRunPolicy"
let systemRunAllowlistKey = "solomonprime.systemRunAllowlist"
let systemRunEnabledKey = "solomonprime.systemRunEnabled"
let locationModeKey = "solomonprime.locationMode"
let locationPreciseKey = "solomonprime.locationPreciseEnabled"
let peekabooBridgeEnabledKey = "solomonprime.peekabooBridgeEnabled"
let deepLinkKeyKey = "solomonprime.deepLinkKey"
let modelCatalogPathKey = "solomonprime.modelCatalogPath"
let modelCatalogReloadKey = "solomonprime.modelCatalogReload"
let cliInstallPromptedVersionKey = "solomonprime.cliInstallPromptedVersion"
let heartbeatsEnabledKey = "solomonprime.heartbeatsEnabled"
let debugPaneEnabledKey = "solomonprime.debugPaneEnabled"
let debugFileLogEnabledKey = "solomonprime.debug.fileLogEnabled"
let appLogLevelKey = "solomonprime.debug.appLogLevel"
let voiceWakeSupported: Bool = ProcessInfo.processInfo.operatingSystemVersion.majorVersion >= 26
