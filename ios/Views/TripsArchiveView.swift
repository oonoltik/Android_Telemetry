//
//  TripsArchiveView.swift
//  TelemetryApp
//
//  Created by Alex on 20.01.26.
//

import SwiftUI
import Combine

struct TripsArchiveView: View {
    
    @EnvironmentObject var sensorManager: SensorManager
    @EnvironmentObject var languageManager: LanguageManager
    
    private func t(_ key: LocalizationKey) -> String {
        languageManager.text(key)
    }
    
    private func localizedArchiveError(_ error: Error) -> String {
        if (error as NSError).domain == "TripArchiveFilterUnsupported" { return t(.archiveFilterUnavailable) }
        let raw = (error as NSError).localizedDescription.lowercased()
        
        if raw.contains("device is not authorized for this driver_id") {
            return t(.deviceNotAuthorizedForDriver)
        }
        
        if raw.contains("not found") {
            return t(.archiveNotFound)
        }
        
        return t(.archiveLoadFailedGeneric)
    }
    
    @State private var trips: [TripSummary] = []
    @State private var isLoading: Bool = false
    @State private var errorText: String? = nil
    @State private var pendingFinishes = 0
    @State private var loadGeneration = UUID()
    @State private var archiveFilter = "distance"
    @State private var totalCount: Int? = nil
    @State private var nextOffset = 0
    @State private var hasMore = false
    @Environment(\.scenePhase) private var scenePhase
    private func updatePendingFinishes() {
        pendingFinishes = NetworkManager.shared.pendingFinishCount(
            driverId: sensorManager.isDriverAuthorizedOnThisDevice ? sensorManager.driverId : "",
            deviceId: sensorManager.deviceIdForDisplay)
    }
    
    private let isoParser: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [
            .withInternetDateTime,
            .withFractionalSeconds
        ]
        return f
    }()
    
    private var displayFormatter: DateFormatter {
        let f = DateFormatter()
        f.locale = languageManager.locale()
        f.timeZone = .current
        f.dateFormat = "d MMM yyyy, HH:mm"
        return f
    }
    
    private func formatDate(_ iso: String) -> String {
        if let date = isoParser.date(from: iso) ?? ISO8601DateFormatter().date(from: iso) {
            return displayFormatter.string(from: date)
        }
        return iso   // fallback, если вдруг формат не распарсился
    }
    
    private func localizedDrivingMode(_ rawMode: String) -> String {
        switch rawMode.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "mixed":
            return t(.drivingModeMixed)
        case "city":
            return t(.drivingModeCity)
        case "highway":
            return t(.drivingModeHighway)
        default:
            return t(.drivingModeUnknown)
        }
    }
    
    private func tripBadgeColor(score: Double?) -> Color {
        guard let score else { return .gray.opacity(0.5) }
        if score >= 80 {
            return .green
        }
        if score >= 60 {
            return .yellow
        }
        return .red
    }
    
    
    var body: some View {
        VStack {
            Picker(t(.tripArchiveTitle), selection: $archiveFilter) {
                Text(t(.archiveAllTrips)).tag("all")
                Text(t(.archiveLongTrips)).tag("distance")
            }
            .pickerStyle(.segmented)
            .padding(.horizontal)
            .onChange(of: archiveFilter) { _ in load() }
            if let totalCount {
                Text(String(format: t(.archiveTotalTrips), totalCount))
                    .font(.subheadline)
                    .foregroundColor(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal)
                    .accessibilityIdentifier("trip_archive_total")
            }
            if pendingFinishes > 0 {
                HStack {
                    Label(String(format: t(.pendingTripFinishes), pendingFinishes), systemImage: "clock")
                        .font(.footnote)
                    Spacer()
                    Button(t(.retry)) {
                        NetworkManager.shared.recoverPendingTripsOnForeground()
                        load()
                    }
                    .font(.footnote)
                }
                .foregroundColor(.secondary)
                .padding(.horizontal)
            }
            if isLoading {
                ProgressView(t(.loading))
                    .padding()
            }
            
            if let errorText {
                VStack(spacing: 12) {
                    Text(errorText)
                        .font(.footnote)
                        .foregroundColor(.secondary)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal)
                    
                    Button {
                        load()
                    } label: {
                        Text(t(.retry))
                            .font(.subheadline.weight(.semibold))
                            .padding(.horizontal, 20)
                            .padding(.vertical, 10)
                            .background(Color.blue.opacity(0.15))
                            .cornerRadius(10)
                    }
                    .buttonStyle(.plain)
                }
                .padding(.bottom, 8)
            }
            
            List {
              ForEach(trips) { trip in
                NavigationLink {
                    TripReportLoaderView(
                        sessionId: trip.session_id,
                        tripDriverId: trip.driver_id
                    )
                    .onAppear {
                        sensorManager.markScreenInteractionInApp()
                    }
                } label: {
                    HStack(alignment: .top, spacing: 10) {
                        let scoreValue = trip.score_v2
                        
                        Circle()
                            .fill(tripBadgeColor(score: scoreValue))
                            .frame(width: 12, height: 12)
                            .padding(.top, 4)
                        
                        VStack(alignment: .leading, spacing: 4) {
                            if FeatureFlags.isDeveloperBuild {
                                Text(String(format: t(.tripIdFormat), trip.session_id))
                                    .font(.footnote)
                                    .lineLimit(1)
                            }
                            
                            if let ended = trip.client_ended_at ?? trip.received_ended_at {
                                Text("\(t(.tripDate)): \(formatDate(ended))")
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                            }
                            
                            HStack(spacing: 12) {
                                if let score = scoreValue {
                                    Text(String(format: "\(t(.score)): %.2f", score))
                                        .foregroundColor(.secondary)
                                } else {
                                    Text(t(.archiveNoScore)).foregroundColor(.secondary)
                                }
                                
                                if let mode = trip.driving_mode {
                                    Text(localizedDrivingMode(mode))
                                        .foregroundColor(.secondary)
                                }
                                
                                if let km = trip.distance_km {
                                    Text(String(format: "%.2f %@", km, t(.km)))
                                        .foregroundColor(.secondary)
                                }
                                
                                if let speed = trip.avg_speed_kmh {
                                    Text(String(format: "%.1f %@", speed, t(.kmh)))
                                        .foregroundColor(.secondary)
                                }
                            }
                            .font(.caption)
                            HStack(spacing: 12) {
                                if let seconds = trip.trip_duration_sec, seconds.isFinite, seconds >= 0, seconds < Double(Int.max) {
                                    Text(String(format: "%d:%02d", Int(seconds) / 60, Int(seconds) % 60))
                                }
                                if let samples = trip.samples_count {
                                    Text(String(format: t(.archiveSamplesCount), samples))
                                }
                            }
                            .font(.caption2)
                            .foregroundColor(.secondary)
                        }
                    }
                    .padding(.vertical, 4)
                }
              }
              if hasMore {
                  Button(t(.archiveLoadMore)) { load(more: true) }
                      .disabled(isLoading)
              }
            }
        }
        .navigationTitle(t(.tripArchiveTitle))
        .onAppear {
            UsageAnalytics.shared.record("trip_archive_opened")
            updatePendingFinishes()
            NetworkManager.shared.recoverPendingTripsOnForeground()
            load()
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active {
                updatePendingFinishes()
                load()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .tripFinishConfirmed)) { _ in
            updatePendingFinishes()
            load()
        }
        .onReceive(Timer.publish(every: 10, on: .main, in: .common).autoconnect()) { _ in
            let previous = pendingFinishes
            updatePendingFinishes()
            if previous != pendingFinishes { load() }
        }
    }
    
    
    
    
    private func load(more: Bool = false) {
        if more && (isLoading || !hasMore) { return }
        if !more { trips = []; nextOffset = 0; hasMore = false; totalCount = nil }
        let offset = nextOffset
        let filter = archiveFilter
        let generation = UUID()
        loadGeneration = generation
        isLoading = true
        errorText = nil

        let effectiveDriverId: String
        if sensorManager.isDriverAuthorizedOnThisDevice {
            effectiveDriverId = sensorManager.driverId
        } else {
            effectiveDriverId = ""
        }

        NetworkManager.shared.fetchRecentTrips(
            deviceId: sensorManager.deviceIdForDisplay,
            driverId: effectiveDriverId,
            limit: 30,
            archiveFilter: filter,
            offset: offset
        ) { result in
            DispatchQueue.main.async {
                guard self.loadGeneration == generation else { return }
                self.isLoading = false
                self.updatePendingFinishes()
                switch result {
                case .success(let page):
                    let items = page.trips
                    let existing = Set(self.trips.map { $0.session_id })
                    self.trips.append(contentsOf: items.filter { !existing.contains($0.session_id) })
                    self.nextOffset = offset + items.count
                    self.totalCount = page.total_count.flatMap { $0 >= 0 ? $0 : nil }
                    self.hasMore = !items.isEmpty && (self.totalCount.map { self.nextOffset < $0 } ?? (items.count == 30))
                    self.errorText = self.trips.isEmpty ? t(.noTripsInArchive) : nil
                case .failure(let err):
                    if !more { self.trips = [] }
                    self.errorText = localizedArchiveError(err)
                }
            }
        }
    }
    
    private struct TripReportLoaderView: View {

        @EnvironmentObject var sensorManager: SensorManager
        @EnvironmentObject var languageManager: LanguageManager

        private func t(_ key: LocalizationKey) -> String {
            languageManager.text(key)
        }

        private func localizedArchiveError(_ error: Error) -> String {
            let raw = (error as NSError).localizedDescription.lowercased()

            if raw.contains("device is not authorized for this driver_id") {
                return t(.deviceNotAuthorizedForDriver)
            }

            if raw.contains("not found") {
                return t(.archiveNotFound)
            }

            return t(.archiveLoadFailedGeneric)
        }

        let sessionId: String
        let tripDriverId: String?
        
        @State private var report: TripReport? = nil
        @State private var errorText: String? = nil
        @State private var isLoading: Bool = false
        
        var body: some View {
            Group {
                if isLoading {
                    ProgressView(t(.reportLoading))
                        .padding()
                } else if let report {
                    TripReportView(
                        report: report,
                        createdBatches: report.batches_count,
                        deliveredBatches: report.batches_count
                        
                    )
                    
                } else if let errorText {
                    Text(errorText)
                        .font(.footnote)
                        .foregroundColor(.secondary)
                        .multilineTextAlignment(.center)
                        .padding()
                } else {
                    Color.clear.onAppear { load() }
                }
            }
            .navigationTitle(t(.report))
        }
        
        private func load() {
            UsageAnalytics.shared.record("trip_report_opened", tripSessionID: sessionId, kind: "manual")
            isLoading = true
            errorText = nil
            report = nil

            let effectiveDriverId = (tripDriverId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

            NetworkManager.shared.fetchTripReport(
                deviceId: sensorManager.deviceIdForDisplay,
                sessionId: sessionId,
                driverId: effectiveDriverId
            ) { result in
                DispatchQueue.main.async {
                    self.isLoading = false
                    switch result {
                    case .success(let r):
                        UsageAnalytics.shared.record("trip_report_result", tripSessionID: sessionId,
                            result: r.local_status == .queued ? "queued" : "ok")
                        self.report = r
                    case .failure(let err):
                        UsageAnalytics.shared.record("trip_report_result", tripSessionID: sessionId, result: "error")
                        self.errorText = localizedArchiveError(err)
                    }
                }
            }
        }
    }
}
    
