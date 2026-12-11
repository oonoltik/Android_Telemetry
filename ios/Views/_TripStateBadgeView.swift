//
//  _TripStateBadgeView.swift
//  TelemetryApp
//
//  Created by Alex on 17.03.26.
//

import SwiftUI

struct _TripStateBadgeView: View {
    let isTripActive: Bool
    let activeText: String
    let idleText: String
    var idleColor: Color = .green

    var body: some View {
        HStack(spacing: 12) {
            Circle()
                .fill(isTripActive ? Color.red : idleColor)
                .frame(width: 12, height: 12)

            Text(isTripActive ? activeText : idleText)
                .font(.headline)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, 4)
        .cardStyle()
    }
}
