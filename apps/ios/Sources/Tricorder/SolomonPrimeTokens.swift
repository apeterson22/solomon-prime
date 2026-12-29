import SwiftUI

/// SolomonPrime @tactical_cyan_hud design tokens for iOS (matching WebUI design-tokens.css
/// and Android SolomonPrimeTokens.kt with zero legacy/cartoon hex values).
public enum SolomonPrimeTokens {
    public static let hexObsidian = "#060B12"
    public static let hexSlateGlass = "#0D1924"
    public static let hexCyan = "#00E5FF"
    public static let hexSteelBlue = "#5B738C"
    public static let hexStatusMint = "#5CC896"
    public static let hexStatusWarn = "#FFB020"
    public static let hexStatusError = "#FF3B5C"

    public static let obsidian = Color(red: 0.024, green: 0.043, blue: 0.071)
    public static let obsidianPure = Color(red: 0.012, green: 0.024, blue: 0.039)
    public static let slateGlass = Color(red: 0.051, green: 0.098, blue: 0.141)
    public static let cyan = Color(red: 0.0, green: 0.898, blue: 1.0)
    public static let cyanSoft = Color(red: 0.0, green: 0.898, blue: 1.0).opacity(0.14)
    public static let steelBlue = Color(red: 0.357, green: 0.451, blue: 0.549)
    public static let steelHairline = Color(red: 0.357, green: 0.451, blue: 0.549).opacity(0.45)
    public static let statusMint = Color(red: 0.361, green: 0.784, blue: 0.588)
    public static let statusMintSoft = Color(red: 0.361, green: 0.784, blue: 0.588).opacity(0.15)
    public static let statusWarn = Color(red: 1.0, green: 0.690, blue: 0.125)
    public static let statusError = Color(red: 1.0, green: 0.231, blue: 0.361)
    public static let textPrimary = Color(red: 0.902, green: 0.945, blue: 1.0)
    public static let textSecondary = Color(red: 0.612, green: 0.710, blue: 0.816)

    public static let cornerRadiusSharp: CGFloat = 2
}
