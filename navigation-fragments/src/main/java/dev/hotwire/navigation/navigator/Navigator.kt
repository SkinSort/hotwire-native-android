package dev.hotwire.navigation.navigator

import android.os.Bundle
import android.view.ViewGroup
import androidx.annotation.IdRes
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavOptions
import androidx.navigation.fragment.FragmentNavigator
import dev.hotwire.core.bridge.Bridge
import dev.hotwire.core.config.Hotwire
import dev.hotwire.core.turbo.nav.Presentation
import dev.hotwire.core.turbo.nav.PresentationContext
import dev.hotwire.core.turbo.session.Session
import dev.hotwire.core.turbo.visit.VisitAction
import dev.hotwire.core.turbo.visit.VisitOptions
import dev.hotwire.core.turbo.visit.VisitProposal
import dev.hotwire.navigation.activities.HotwireActivity
import dev.hotwire.navigation.config.HotwireNavigation
import dev.hotwire.navigation.destinations.HotwireDestination
import dev.hotwire.navigation.destinations.HotwireDestinationAnimations
import dev.hotwire.navigation.destinations.HotwireDialogDestination
import dev.hotwire.navigation.logging.logDebug
import dev.hotwire.navigation.routing.Router
import dev.hotwire.navigation.session.SessionModalResult
import dev.hotwire.navigation.session.SessionViewModel
import dev.hotwire.navigation.util.location

class Navigator(
    val host: NavigatorHost,
    val configuration: NavigatorConfiguration,
    val activity: HotwireActivity
) {
    private val navController = host.navController

    /**
     * The currently active dialog destination on the backstack if present, otherwise null.
     * Dialog fragments are added to the Activity window and are not added directly to the
     * [NavigatorHost] childFragmentManager.
     */
    internal var currentDialogDestination: HotwireDialogDestination? = null

    /**
     * Retrieves the currently active [HotwireDestination] on the backstack.
     */
    val currentDestination: HotwireDestination?
        get() = currentDialogDestination as? HotwireDestination
            ?: if (isReady()) {
                host.childFragmentManager.primaryNavigationFragment as? HotwireDestination
            } else {
                null
            }

    /**
     * Gets the location for the current destination.
     */
    val location: String?
        get() = navController.currentBackStackEntry?.location

    /**
     * Gets the location for the previous destination on the backstack.
     */
    val previousLocation: String?
        get() = navController.previousBackStackEntry?.location

    // A held or unvisited tab needs neither WebView. Lifecycle operations must only
    // touch sessions already created by a destination.
    private var page: Session? = null
    private var modal: Session? = null

    /** Check the page renderer without starting an unused tab. */
    val isRenderProcessGone: Boolean
        get() = page?.isRenderProcessGone == true

    /**
     * The [Session] instance that is shared with all destinations that are
     * hosted inside this [NavigatorHost]. It's replaced with a new instance
     * when its WebView's render process is gone, so don't keep a reference to
     * it or its WebView.
     */
    val session: Session
        get() = page ?: createSession(forModalContext = false).also { page = it }

    /**
     * The session shared by modal destinations. Its separate WebView allows
     * the default session to retain its page while a modal is visible.
     */
    val modalSession: Session
        get() = modal ?: createSession(forModalContext = true).also { modal = it }

    internal fun replaceSessionIfRenderProcessGone(forModalContext: Boolean) {
        val previousSession = (if (forModalContext) modal else page) ?: return
        if (!previousSession.isRenderProcessGone) return

        logEvent("replaceSessionIfRenderProcessGone", "modal" to forModalContext)
        val newSession = createSession(forModalContext)
        if (forModalContext) {
            modal = newSession
        } else {
            page = newSession
        }
        previousSession.destroyWebView()
    }

    internal fun resetSessions() {
        page?.reset()
        modal?.reset()
    }

    /** Called when the host is destroyed and neither session can be reused. */
    internal fun destroySession() {
        page?.destroyWebView()
        modal?.destroyWebView()
    }

    private fun Session.destroyWebView() {
        // Pending work from this session may still finish after replacement.
        currentVisit?.callback = null
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
    }

    private fun createSession(forModalContext: Boolean): Session {
        val sessionSuffix = if (forModalContext) "-modal" else ""
        return Session(
            sessionName = "${configuration.name}$sessionSuffix",
            activity = activity,
            webView = Hotwire.config.makeCustomWebView(activity)
        ).also {
            if (HotwireNavigation.registeredBridgeComponentFactories.isNotEmpty()) {
                Bridge.initialize(it.webView)
            }
        }
    }

    internal fun shouldRouteToModalResult(result: SessionModalResult): Boolean {
        val rule = navigatorRuleFromModalResult(result)

        return rule.newNavigationMode != NavigatorMode.NONE
    }

    internal fun willRouteToNewDestinationWithModalResult(result: SessionModalResult): Boolean {
        val rule = navigatorRuleFromModalResult(result)

        return rule.newNavigationMode != NavigatorMode.NONE &&
                rule.newNavigationMode != NavigatorMode.REFRESH
    }

    /**
     * Returns whether the navigator and its host are ready for navigation. It is not
     * ready for navigation if the host view is not attached or the start destination
     * has not been created yet.
     */
    fun isReady(): Boolean {
        return host.isReady()
    }

    /**
     * Returns whether the current destination is the only backstack entry.
     */
    fun isAtStartDestination(): Boolean {
        return navController.previousBackStackEntry == null
    }

    /**
     * Pops the backstack to the previous destination.
     */
    fun pop() {
        navigateWhenReady {
            val dialogDestination = currentDialogDestination
            if (dialogDestination != null) {
                dialogDestination.closeDialog()
            } else {
                navController.popBackStack()
            }
        }
    }

    /**
     * Routes to the specified location. The resulting destination and its presentation
     * will be determined using the path configuration rules.
     *
     * @param location The location to navigate to.
     * @param options Visit options to apply to the visit. (optional)
     * @param bundle Bundled arguments to pass to the destination. (optional)
     * @param extras Extras that can be passed to enable Fragment specific behavior. (optional)
     */
    fun route(
        location: String,
        options: VisitOptions = VisitOptions(),
        bundle: Bundle? = null,
        extras: FragmentNavigator.Extras? = null
    ) {

        if (getRouteDecision(location, options, bundle) == Router.Decision.CANCEL) {
            return
        }

        val rule = NavigatorRule(
            location = location,
            visitOptions = options,
            bundle = bundle,
            navOptions = navOptions(location, options.action),
            extras = extras,
            pathConfiguration = Hotwire.config.pathConfiguration,
            navigatorName = configuration.name,
            controller = currentControllerForLocation(location)
        )

        logEvent(
            "navigate", "location" to rule.newLocation,
            "options" to options,
            "currentContext" to rule.currentPresentationContext,
            "newContext" to rule.newPresentationContext,
            "presentation" to rule.newPresentation
        )

        when (rule.newNavigationMode) {
            NavigatorMode.DISMISS_MODAL -> {
                dismissModalContextWithResult(rule)
            }
            NavigatorMode.TO_MODAL -> {
                navigateToModalContext(rule)
            }
            NavigatorMode.IN_CONTEXT -> {
                navigateWithinContext(rule)
            }
            NavigatorMode.REFRESH -> {
                currentDestination?.refresh(displayProgress = false)
            }
            NavigatorMode.NONE -> {
                // Do nothing
            }
        }
    }

    /**
     * Clears the navigation backstack to the start destination.
     */
    fun clearAll(onCleared: () -> Unit = {}) {
        if (isAtStartDestination()) {
            onCleared()
            return
        }

        navigateWhenReady {
            // If a dialog is on top of the backstack, close it first
            currentDialogDestination?.closeDialog()

            // Stop if a pop is refused, otherwise the loop never terminates.
            do {
                val popped = navController.popBackStack()
            } while (
                popped && !isAtStartDestination()
            )

            onCleared()
        }
    }

    /**
     * Resets the [Navigator] along with its [NavigatorHost] and [Session] instance.
     * The entire navigation graph is reset to its original starting point.
     */
    fun reset(onReset: () -> Unit = {}) {
        navigateWhenReady {
            clearAll {
                resetSessions()

                // Detach WebViews from any previous view hierarchy so they can
                // be attached after the navigation graph is rebuilt.
                page?.webView?.let { (it.parent as? ViewGroup)?.removeView(it) }
                modal?.webView?.let { (it.parent as? ViewGroup)?.removeView(it) }

                host.resetControllerGraph()

                if (host.view == null) {
                    onReset()
                } else {
                    host.requireView().post { onReset() }
                }
            }
        }
    }

    /**
     * Finds the registered navigator host associated with the provided resource ID.
     *
     * @param navigatorHostId
     * @return The [NavigatorHost] instance if it's view has been created and it has
     *  been registered with the Activity, otherwise `null`.
     */
    fun findNavigatorHost(@IdRes navigatorHostId: Int): NavigatorHost? {
        return activity.delegate.findNavigatorHost(navigatorHostId)
    }

    private fun navigateWhenReady(onReady: () -> Unit) {
        val destination = currentDestination
        val onReadyWhenStateAllows = { runWhenFragmentStateNotSaved(onReady) }

        if (destination != null) {
            destination.onBeforeNavigation()
            destination.prepareNavigation(onReadyWhenStateAllows)
        } else {
            onReadyWhenStateAllows()
        }
    }

    /**
     * The fragment navigators silently ignore navigate/pop calls once the FragmentManager
     * has saved its state (e.g. the app was backgrounded, or another Activity such as a
     * paywall is on top). Defer the navigation until the host is started again so it is
     * neither dropped nor spun on by the pop loops, which previously caused ANRs.
     */
    private fun runWhenFragmentStateNotSaved(block: () -> Unit) {
        // prepareNavigation can post the WebView detach. Its host may have
        // been removed by the time we get here (ANDROID-DV).
        if (!host.isAdded || host.isRemoving || host.lifecycle.currentState == Lifecycle.State.DESTROYED) return

        if (!host.childFragmentManager.isStateSaved) {
            block()
            return
        }

        logEvent("navigationDeferredUntilStarted")
        host.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                owner.lifecycle.removeObserver(this)
                if (host.isAdded && !host.isRemoving) block()
            }
        })
    }

    private fun navigateWithinContext(rule: NavigatorRule) {
        logEvent(
            "navigateWithinContext",
            "location" to rule.newLocation,
            "presentation" to rule.newPresentation
        )

        when (rule.newPresentation) {
            Presentation.POP -> navigateWhenReady {
                popBackStack(rule)
            }
            Presentation.REPLACE -> navigateWhenReady {
                popBackStack(rule)
                navigateToLocation(rule)
            }
            Presentation.PUSH -> navigateWhenReady {
                // Only permit one dialog instance on top of the stack
                if (currentDialogDestination != null) {
                    popBackStack(rule)
                }

                navigateToLocation(rule)
            }
            Presentation.REPLACE_ROOT -> navigateWhenReady {
                replaceRootLocation(rule)
            }
            Presentation.CLEAR_ALL -> navigateWhenReady {
                clearAll()
            }
            else -> {
                throw IllegalStateException("Unexpected Presentation for navigating within context")
            }
        }
    }

    private fun navigateToModalContext(rule: NavigatorRule) {
        logEvent(
            "navigateToModalContext",
            "location" to rule.newLocation
        )

        when (rule.newPresentation) {
            Presentation.REPLACE -> {
                currentDestination?.onBeforeNavigation()
                popBackStack(rule)
                navigateToLocation(rule)
            }
            else -> {
                currentDestination?.onBeforeNavigation()
                navigateToLocation(rule)
            }
        }
    }

    private fun dismissModalContextWithResult(rule: NavigatorRule) {
        logEvent(
            "dismissModalContextWithResult",
            "location" to rule.newLocation,
            "uri" to rule.newDestinationUri,
            "presentation" to rule.newPresentation
        )

        navigateWhenReady {
            val isDialog = currentDialogDestination != null
            if (isDialog) {
                // Pop the backstack before sending the modal result, since the
                // underlying fragment is still active and will receive the
                // result immediately. This allows the modal result flow to
                // behave exactly like full screen fragments.
                popModalsFromBackStack(rule)
                sendModalResult(rule)
            } else {
                sendModalResult(rule)
                popModalsFromBackStack(rule)
            }
        }
    }

    private fun popModalsFromBackStack(rule: NavigatorRule) {
        // Stop if a pop is refused, otherwise the loop never terminates.
        do {
            val popped = popBackStack(rule)
        } while (
            popped && rule.controller.currentBackStackEntry.isModalContext
        )
    }

    private fun popBackStack(rule: NavigatorRule): Boolean {
        logEvent(
            "popFromBackStack",
            "location" to rule.controller.currentBackStackEntry.location.orEmpty()
        )

        currentDialogDestination = null
        return rule.controller.popBackStack()
    }

    private fun sendModalResult(rule: NavigatorRule) {
        // Save the modal result with VisitOptions so it can be retrieved
        // by the previous destination when the backstack is popped.
        sessionViewModel().sendModalResult(
            checkNotNull(rule.newModalResult)
        )
    }

    private fun navigatorRuleFromModalResult(result: SessionModalResult): NavigatorRule {
        return NavigatorRule(
            location = result.location,
            visitOptions = result.options,
            bundle = result.bundle,
            navOptions = navOptions(result.location, result.options.action),
            extras = null,
            pathConfiguration = Hotwire.config.pathConfiguration,
            navigatorName = configuration.name,
            controller = currentControllerForLocation(result.location)
        )
    }

    private fun replaceRootLocation(rule: NavigatorRule) {
        if (rule.newDestination == null) {
            logEvent(
                "replaceRootLocation",
                "location" to rule.newLocation,
                "error" to "No destination found",
                "uri" to rule.newDestinationUri
            )
            return
        }

        logEvent(
            "replaceRootLocation",
            "location" to rule.newLocation,
            "uri" to rule.newDestinationUri
        )
        rule.controller.navigate(rule.newDestination.id, rule.newBundle, rule.newNavOptions)
    }

    private fun navigateToLocation(rule: NavigatorRule) {
        // Save the VisitOptions so it can be retrieved by the next
        // destination. When response.responseHTML is present it is
        // too large to save directly within the args bundle.
        sessionViewModel().saveVisitOptions(rule.newVisitOptions)

        rule.newDestination?.let {
            logEvent(
                "navigateToLocation",
                "location" to rule.newLocation,
                "uri" to rule.newDestinationUri
            )
            rule.controller.navigate(it.id, rule.newBundle, rule.newNavOptions, rule.newExtras)
            return
        }

        logEvent(
            "navigateToLocation",
            "location" to rule.newLocation,
            "warning" to "No destination found",
            "uri" to rule.newDestinationUri
        )

        rule.newFallbackDestination?.let {
            logEvent(
                "navigateToLocation",
                "location" to rule.newLocation,
                "fallbackUri" to "${rule.newFallbackUri}"
            )
            rule.controller.navigate(it.id, rule.newBundle, rule.newNavOptions, rule.newExtras)
            return
        }

        logEvent(
            "navigateToLocation",
            "location" to rule.newLocation,
            "error" to "No fallback destination found"
        )
    }

    private fun currentControllerForLocation(location: String): NavController {
        val customNavigator = currentDestination?.customNavigatorForNavigation(location)
        return customNavigator?.navController ?: navController
    }

    private fun getRouteDecision(
        location: String,
        options: VisitOptions,
        bundle: Bundle?
    ): Router.Decision {
        val proposal = VisitProposal(
            location = location,
            options = options,
            properties = Hotwire.config.pathConfiguration.properties(location),
            bundle = bundle
        )

        val customDecision = currentDestination?.customRouteDecision(proposal)

        val decision = customDecision ?: HotwireNavigation.router.decideRoute(
            proposal = proposal,
            configuration = configuration,
            activity = activity
        )

        logEvent(
            "routeDecision",
            "location" to location,
            "decision" to decision
        )
        return decision
    }

    private fun navOptions(newLocation: String, action: VisitAction): NavOptions {
        val newPathProperties = Hotwire.config.pathConfiguration.properties(newLocation)
        val location = currentDestination?.location ?: ""

        val customOptions = currentDestination?.customNavigationOptions(
            newLocation = newLocation,
            newPathProperties = newPathProperties,
            action = action
        )

        return customOptions ?: HotwireDestinationAnimations.defaultNavOptions(
            currentPathProperties = Hotwire.config.pathConfiguration.properties(location),
            newPathProperties = newPathProperties,
            action = action
        )
    }

    private fun sessionViewModel() = SessionViewModel.get(
        sessionName = configuration.name,
        activity = activity
    )

    private val NavBackStackEntry?.isModalContext: Boolean
        get() = this?.arguments?.presentationContext == PresentationContext.MODAL

    private fun logEvent(event: String, vararg params: Pair<String, Any>) {
        val destinationName = currentDestination?.fragment?.javaClass?.simpleName
        val attributes = params.toMutableList().apply {
            add(0, "navigator" to configuration.name)
            add("currentFragment" to (destinationName ?: "NONE"))
        }
        logDebug(event, attributes)
    }
}
