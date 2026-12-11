//
//  WaterGlassFullScreenView.swift
//  TelemetryApp
//
//  Created by Alex on 24.01.26.
//

//
//  WaterGlassFullScreenView.swift
//  TelemetryApp
//

import SwiftUI

struct WaterGlassFullScreenView: View {
    @EnvironmentObject var sensorManager: SensorManager
    @EnvironmentObject var waterGame: WaterGameManager
    @EnvironmentObject var languageManager: LanguageManager
    
    @Environment(\.scenePhase) private var scenePhase
    @State private var isGameOver: Bool = false
    
    @State private var totalSpilledRawPercent: Double = 0
    @State private var refillBonusPercent: Double = 0    
    
    @Environment(\.dismiss) private var dismiss
    
    private func t(_ key: LocalizationKey) -> String {
        languageManager.text(key)
    }
    
    var body: some View {
        GeometryReader { geo in
            ScrollView {
                FishGameScreenLayout(viewportHeight: geo.size.height) {
                    VStack(spacing: 8) {
                        HStack {
                            Button {
                                sensorManager.markScreenInteractionInApp()
                                dismiss()
                            } label: {
                                Text(t(.close))
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundColor(.white)
                                    .padding(.horizontal, 12)
                                    .frame(minHeight: 44)
                                    .background(Color(red: 0, green: 0.45, blue: 0.95),
                                                in: RoundedRectangle(cornerRadius: 10))
                            }
                            .accessibilityIdentifier("fish_close")
                            Spacer(minLength: 0)
                        }
                        Text(isGameOver ? t(.glassGameOver) : t(.glassGameRunning))
                            .font((geo.size.height < 670 ? Font.title2 : .title).weight(.semibold))
                            .foregroundColor(isGameOver ? Color.red.opacity(0.9) : Color.white.opacity(0.9))
                            .multilineTextAlignment(.center)
                            .fixedSize(horizontal: false, vertical: true)
                        if !isGameOver {
                            Text("\(t(.glassGameSpilled)) \(String(format: "%.1f%%", totalSpilledRawPercent))")
                                .font(.system(.subheadline, design: .monospaced).weight(.semibold))
                                .foregroundColor(.white.opacity(0.9))
                            Text("\(t(.glassGameBonus)) \(String(format: "%.1f%%", refillBonusPercent))")
                                .font(.system(.subheadline, design: .monospaced).weight(.semibold))
                                .foregroundColor(.green.opacity(0.9))
                        }
                    }
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 16)

                    GeometryReader { field in
                        let scale = min(1, max(0.01, min(field.size.width / 300, field.size.height / 560)))
                        // Keep the original physics coordinate system. Only presentation scales.
                        WaterGlassView(
                            roll: waterGame.waterTiltRoll,
                            pitch: waterGame.waterTiltPitch,
                            energy: waterGame.waterWaveEnergy,
                            spillSeverity: waterGame.waterSpillSeverity,
                            isGameOver: $isGameOver,
                            deviceId: sensorManager.deviceId,
                            driverId: sensorManager.driverId,
                            sessionId: sensorManager.sessionId
                        )
                        .frame(width: 300, height: 560)
                        .scaleEffect(scale)
                        .frame(width: field.size.width, height: field.size.height)
                        .accessibilityIdentifier("fish_field")
                        .onPreferenceChange(SpillStatsPreferenceKey.self) { stats in
                            totalSpilledRawPercent = stats.totalSpilledRawPercent
                            refillBonusPercent = stats.refillBonusPercent
                        }
                    }
                    Text(t(.glassGameHint))
                        .font(.footnote)
                        .foregroundColor(.white.opacity(0.75))
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, 16)
                        .accessibilityIdentifier("fish_hint")
                }
                .frame(maxWidth: .infinity)
            }
            .background(Color.black.ignoresSafeArea())
        }
        .onAppear { sensorManager.startWaterVisualization() }
        .onDisappear { sensorManager.stopWaterVisualization() }
        .onChange(of: scenePhase) { ph in
            if ph == .active {
                sensorManager.startWaterVisualization()
            } else {
                sensorManager.stopWaterVisualization()
            }
        }
    }
}

// Measure real text heights, then fit the glass in the remaining safe-area space.
// On very short screens or accessibility sizes, the screen scrolls instead of
// clipping controls. The WaterGlassView always has its original 300x560 frame.
struct FishGameScreenLayout: Layout {
    let viewportHeight: CGFloat
    static let minimumFieldHeight: CGFloat = 140
    static let spacing: CGFloat = 8

    static func fieldHeight(viewport: CGFloat, header: CGFloat, footer: CGFloat) -> CGFloat {
        max(minimumFieldHeight, min(560, viewport - header - footer - 2 * spacing - 8))
    }

    private func measurements(width: CGFloat, subviews: Subviews) -> (CGFloat, CGFloat, CGFloat, CGFloat) {
        let header = subviews[0].sizeThatFits(.init(width: width, height: nil)).height
        let footer = subviews[2].sizeThatFits(.init(width: width, height: nil)).height
        let field = Self.fieldHeight(viewport: viewportHeight, header: header, footer: footer)
        return (header, field, footer, max(viewportHeight, header + field + footer + 2 * Self.spacing + 8))
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? 375
        guard subviews.count == 3 else { return .zero }
        return CGSize(width: width, height: measurements(width: width, subviews: subviews).3)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard subviews.count == 3 else { return }
        let (header, field, footer, _) = measurements(width: bounds.width, subviews: subviews)
        let gap = max(Self.spacing, (bounds.height - header - field - footer - 8) / 2)
        var y = bounds.minY + 4
        for (index, height) in [header, field, footer].enumerated() {
            subviews[index].place(at: CGPoint(x: bounds.midX, y: y), anchor: .top,
                                  proposal: .init(width: bounds.width, height: height))
            y += height + gap
        }
    }
}
