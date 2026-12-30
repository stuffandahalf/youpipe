// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.utilities

import io.vertx.ext.web.RoutingContext

/* browser URL update requested by a handler (e.g. HX-Push-Url / HX-Redirect) */
public data class RouteChangeOptions(
	var route: String? = null,
	var updateMethod: String? = "HX-Push-Url",
	var preserveScroll: Boolean = false)

public object RoutingUtil {
	public const val PRESERVE_SCROLL_KEY: String = "preserveScroll"

	/* redirect to an app route, prefixing it with the reverse-proxy base path when present */
	public fun redirect(ctx: RoutingContext, path: String) {
		ctx.redirect(buildUrl(ctx, path))
	}

	/* join an app route with the current reverse-proxy base path */
	public fun buildUrl(ctx: RoutingContext, path: String): String {
		val baseUrl = ctx.data<String>()["baseUrl"] ?: ""
		return LinkUtility.buildUrl(baseUrl, path)
	}

	public fun isFragment(ctx: RoutingContext): Boolean {
		return ctx.request().getHeader("HX-Request") != null
			&& ctx.request().getHeader("HX-History-Restore-Request") == null
	}

	public fun shouldRetargetPageFragment(isFragment: Boolean, pageTemplate: String?, urlUpdateOptions: RouteChangeOptions?): Boolean =
		isFragment && pageTemplate != null && urlUpdateOptions?.updateMethod != null

	public fun pageFragmentSwap(urlUpdateOptions: RouteChangeOptions?): String =
		if (urlUpdateOptions?.preserveScroll == true) "innerHTML show:none" else "innerHTML scroll:top"

	public fun shouldPreserveComponentScroll(isFragment: Boolean, pageTemplate: String?, urlUpdateOptions: RouteChangeOptions?): Boolean =
		isFragment && pageTemplate != null && urlUpdateOptions?.preserveScroll == true

	public fun retargetPageFragment(ctx: RoutingContext, isFragment: Boolean, pageTemplate: String?) {
		val urlUpdateOptions = ctx.data<RouteChangeOptions>()["urlUpdateOptions"]
		if (ctx.data<Boolean>()[PRESERVE_SCROLL_KEY] == true) {
			urlUpdateOptions?.preserveScroll = true
		}
		if (shouldRetargetPageFragment(isFragment, pageTemplate, urlUpdateOptions)) {
			ctx.response()
				.putHeader("HX-Retarget", "main")
				.putHeader("HX-Reswap", pageFragmentSwap(urlUpdateOptions))
		} else if (shouldPreserveComponentScroll(isFragment, pageTemplate, urlUpdateOptions)) {
			ctx.response().putHeader("HX-Reswap", "outerHTML show:none")
		}
	}

	/* apply the browser URL update (HX-Push-Url / HX-Redirect / HX-Replace-Url) requested via
	   RouteChangeOptions; falls back to no URL push for requests that didn't ask for one */
	public fun updateUrl(ctx: RoutingContext) {
		val opts = ctx.data<RouteChangeOptions>()["urlUpdateOptions"]
		if (opts?.updateMethod != null) {
			val route = opts.route ?: buildUrl(ctx, ctx.request().uri())
			ctx.response().putHeader(opts.updateMethod, route)
		} else {
			ctx.response().putHeader("HX-Push-Url", "false")
		}
	}
}
