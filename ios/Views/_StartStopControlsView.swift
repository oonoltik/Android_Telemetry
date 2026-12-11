//
//  _StartStopControlsView.swift
//  TelemetryApp
//
//  Created by Alex on 17.03.26.
//

import SwiftUI

struct _StartStopControlsView: View {
    let startTitle: String
    let stopTitle: String
    let canStart: Bool
    let canStop: Bool
    let onStart: () -> Void
    let onStop: () -> Void
    var compact = false
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(spacing: 8)) : AnyLayout(HStackLayout(spacing: 12))
        layout {
            Button(action: onStart) {
                Text(startTitle)
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .padding(.vertical, compact ? 0 : 6)
            }
            .buttonStyle(.borderedProminent)
            .disabled(!canStart)
            .accessibilityIdentifier("manual_trip_start")

            Button(action: onStop) {
                Text(stopTitle)
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .padding(.vertical, compact ? 0 : 6)
            }
            .buttonStyle(.bordered)
            .disabled(!canStop)
            .accessibilityIdentifier("manual_trip_stop")
        }
    }
}
