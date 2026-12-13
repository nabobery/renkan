import Shared
import SwiftUI
import UIKit

@main
struct RenkanIosApp: App {
    var body: some Scene {
        WindowGroup {
            RenkanView()
                .ignoresSafeArea()
        }
    }
}

private struct RenkanView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        RenkanViewControllerKt.RenkanViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
