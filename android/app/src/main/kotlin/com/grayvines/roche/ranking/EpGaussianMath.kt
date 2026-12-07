@file:Suppress("MagicNumber", "TooManyFunctions")

package com.grayvines.roche.ranking

import kotlin.math.abs
import kotlin.math.min

internal object EpGaussianMath {
    private const val THRESHOLD: Double = 1e-6
    internal val SQRT2: Double = EpMomentMath.SQRT2

    private class ParallelEpBuffers(
        val nItems: Int,
        pairs: List<Pair<Int, Int>>,
        alpha: Double,
    ) {
        val pairA = IntArray(pairs.size)
        val pairB = IntArray(pairs.size)
        val pairEdgeIdx = IntArray(pairs.size)
        val edgeLo: IntArray
        val edgeHi: IntArray
        val mean = DoubleArray(nItems)
        val prevMean = DoubleArray(nItems)
        val diagCov = DoubleArray(nItems) { 1.0 / alpha }
        val prevDiagCov = DoubleArray(nItems) { 1.0 / alpha }
        val edgeCov: DoubleArray
        val tau = DoubleArray(pairs.size)
        val nu = DoubleArray(pairs.size)
        val xs = DoubleArray(nItems)
        val workspace = EpCholeskyWorkspace(nItems)
        val scratch = EpMomentScratch()

        init {
            val edgeLookup = HashMap<Long, Int>(pairs.size)
            val loList = ArrayList<Int>()
            val hiList = ArrayList<Int>()
            for (i in pairs.indices) {
                val (a, b) = pairs[i]
                pairA[i] = a
                pairB[i] = b
                val lo = min(a, b)
                val hi = if (a <= b) b else a
                val edgeKey = lo.toLong() shl 32 or (hi.toLong() and 0xFFFF_FFFFL)
                val edgeIdx =
                    edgeLookup.getOrPut(edgeKey) {
                        val next = loList.size
                        loList.add(lo)
                        hiList.add(hi)
                        next
                    }
                pairEdgeIdx[i] = edgeIdx
            }
            edgeLo = loList.toIntArray()
            edgeHi = hiList.toIntArray()
            edgeCov = DoubleArray(edgeLo.size)
        }
    }

    private class SequentialEpBuffers(val nItems: Int, m: Int, alpha: Double) {
        val mean = DoubleArray(nItems)
        val cov =
            DoubleArray(nItems * nItems).also { arr ->
                for (i in 0 until nItems) arr[i * nItems + i] = 1.0 / alpha
            }
        val tau = DoubleArray(m)
        val nu = DoubleArray(m)
        val prec = DoubleArray(nItems * nItems)
        val xs = DoubleArray(nItems)
        val diffCol = DoubleArray(nItems)
        val workspace = EpCholeskyWorkspace(nItems)
        val scratch = EpMomentScratch()
    }

    private val MACHINE_EPSILON: Double = Math.ulp(1.0)
    private const val OSCILLATION_RATIO: Double = 0.99
    private const val DAMPING_DECAY: Double = 0.7
    private const val MIN_DAMPING: Double = 0.2
    private const val MAX_FLOOR_STAGNATION: Int = 6

    fun epPairwiseComponent(
        nItems: Int,
        pairs: List<Pair<Int, Int>>,
        alpha: Double,
        maxIter: Int,
    ): Pair<DoubleArray, DoubleArray>? =
        epPairwiseComponentParallel(nItems, pairs, alpha, maxIter)
            ?: epPairwiseComponentSequential(nItems, pairs, alpha, maxIter)

    /**
     * Synchronous (parallel-site) EP: evaluates all M pairs in O(M) against the current joint
     * Gaussian and refreshes (diagCov, edgeCov, mean) once per sweep via [EpCholeskyWorkspace],
     * evaluating covariances only on diagonals and unique undirected edges. Uses adaptive damping
     * on oscillation and bails out early to sequential EP if stalled at the damping floor.
     */
    private class ParallelDampingTracker {
        var damping: Double = 1.0
        var prevResidual: Double = Double.POSITIVE_INFINITY
        var stagnantAtFloor: Int = 0

        fun updateAndShouldAbort(iter: Int, residual: Double): Boolean {
            val oscillating = iter > 0 && residual > prevResidual * OSCILLATION_RATIO
            prevResidual = residual
            return if (oscillating && damping <= MIN_DAMPING) {
                stagnantAtFloor += 1
                stagnantAtFloor >= MAX_FLOOR_STAGNATION
            } else {
                if (oscillating) {
                    damping = (damping * DAMPING_DECAY).coerceAtLeast(MIN_DAMPING)
                }
                stagnantAtFloor = 0
                false
            }
        }
    }

    internal fun epPairwiseComponentParallel(
        nItems: Int,
        pairs: List<Pair<Int, Int>>,
        alpha: Double,
        maxIter: Int,
    ): Pair<DoubleArray, DoubleArray>? {
        val state = ParallelEpBuffers(nItems, pairs, alpha)
        val tracker = ParallelDampingTracker()
        var iter = 0
        var aborted = false
        var result: Pair<DoubleArray, DoubleArray>? = null
        while (iter < maxIter && result == null && !aborted) {
            val residual = runParallelEpSweep(state, alpha, tracker.damping)
            if (residual == null || !refreshParallelPosterior(state)) {
                aborted = true
            } else if (isParallelConverged(state, residual)) {
                val ok = state.diagCov.all { it >= 0.0 }
                result = if (ok) state.mean to state.diagCov else null
                aborted = !ok
            } else {
                state.workspace.writeEdgeCovs(state.edgeLo, state.edgeHi, state.edgeCov)
                aborted = tracker.updateAndShouldAbort(iter, residual)
            }
            iter += 1
        }
        return result
    }

    private fun refreshParallelPosterior(state: ParallelEpBuffers): Boolean {
        state.mean.copyInto(state.prevMean)
        state.diagCov.copyInto(state.prevDiagCov)
        if (!state.workspace.factorSolveAndInvertL(state.xs, state.mean)) return false
        state.workspace.writeDiagCov(state.diagCov)
        return true
    }

    private fun isParallelConverged(state: ParallelEpBuffers, residual: Double): Boolean {
        val meanDelta = maxFiniteVecDelta(state.mean, state.prevMean) ?: return false
        val varDelta = maxFiniteVecDelta(state.diagCov, state.prevDiagCov) ?: return false
        return residual <= THRESHOLD && meanDelta <= THRESHOLD && varDelta <= THRESHOLD
    }

    private fun runParallelEpSweep(
        state: ParallelEpBuffers,
        alpha: Double,
        damping: Double,
    ): Double? {
        val n = state.nItems
        val sys = state.workspace.sys
        sys.fill(0.0)
        for (d in 0 until n) {
            sys[d * n + d] = alpha
        }
        state.xs.fill(0.0)

        var maxResidual = 0.0
        var valid = true
        for (i in state.pairA.indices) {
            val residual = updateParallelSite(state, i, damping)
            if (residual == null) {
                valid = false
                break
            }
            if (residual > maxResidual) maxResidual = residual
        }
        return if (valid) maxResidual else null
    }

    @Suppress("LongParameterList")
    private fun computeSiteMomentsInto(
        fVar: Double,
        fMean: Double,
        tauCur: Double,
        nuCur: Double,
        scratch: EpMomentScratch,
    ): Boolean {
        if (fVar <= 0.0 || !fVar.isFinite()) return false
        val tauTot = 1.0 / fVar
        val nuTot = tauTot * fMean
        val tauCav = tauTot - tauCur
        if (tauCav <= 0.0 || !tauCav.isFinite()) return false
        val nuCav = nuTot - nuCur
        val covCav = 1.0 / tauCav
        EpMomentMath.matchMomentsLogitInto(covCav * nuCav, covCav, scratch)
        val dlogpart = scratch.dlogpart
        val d2logpart = scratch.d2logpart
        val denom = 1.0 + d2logpart / tauCav
        val valid =
            dlogpart.isFinite() &&
                d2logpart.isFinite() &&
                denom.isFinite() &&
                abs(denom) > MACHINE_EPSILON
        val tHat = if (valid) -d2logpart / denom else Double.NaN
        val nHat = if (valid) (dlogpart - nuCav / tauCav * d2logpart) / denom else Double.NaN
        scratch.siteFVar = fVar
        scratch.siteFMean = fMean
        scratch.siteTHat = tHat
        scratch.siteNHat = nHat
        return tHat.isFinite() && nHat.isFinite()
    }

    private fun updateParallelSite(
        state: ParallelEpBuffers,
        index: Int,
        damping: Double,
    ): Double? {
        val a = state.pairA[index]
        val b = state.pairB[index]
        val fVar =
            state.diagCov[a] + state.diagCov[b] - 2.0 * state.edgeCov[state.pairEdgeIdx[index]]
        val fMean = state.mean[a] - state.mean[b]
        val scratch = state.scratch
        if (!computeSiteMomentsInto(fVar, fMean, state.tau[index], state.nu[index], scratch)) {
            return null
        }
        val resT = abs(scratch.siteTHat - state.tau[index])
        val resN = abs(scratch.siteNHat - state.nu[index])
        val nextT = dampValue(state.tau[index], scratch.siteTHat, damping)
        val nextN = dampValue(state.nu[index], scratch.siteNHat, damping)
        return if (allFinite(resT, resN, nextT, nextN)) {
            accumulateParallelSite(state, index, a, b, nextT, nextN)
            if (resT >= resN) resT else resN
        } else {
            null
        }
    }

    private fun dampValue(current: Double, target: Double, damping: Double): Double =
        if (damping >= 1.0) target else (1.0 - damping) * current + damping * target

    @Suppress("LongParameterList")
    private fun accumulateParallelSite(
        state: ParallelEpBuffers,
        index: Int,
        a: Int,
        b: Int,
        nextT: Double,
        nextN: Double,
    ) {
        val n = state.nItems
        val lo = min(a, b)
        val hi = if (a <= b) b else a
        state.tau[index] = nextT
        state.nu[index] = nextN
        val sys = state.workspace.sys
        sys[a * n + a] += nextT
        sys[b * n + b] += nextT
        sys[hi * n + lo] -= nextT
        state.xs[a] += nextN
        state.xs[b] -= nextN
    }

    internal fun epPairwiseComponentSequential(
        nItems: Int,
        pairs: List<Pair<Int, Int>>,
        alpha: Double,
        maxIter: Int,
    ): Pair<DoubleArray, DoubleArray>? {
        val state = SequentialEpBuffers(nItems, pairs.size, alpha)
        var result: Pair<DoubleArray, DoubleArray>? = null
        var aborted = false
        var iter = 0
        while (iter < maxIter && result == null && !aborted) {
            val maxDelta = runSingleEpIteration(state, pairs, nItems, alpha)
            if (maxDelta == null) {
                aborted = true
            } else if (maxDelta <= THRESHOLD) {
                val posterior = extractValidPosterior(state, nItems)
                result = posterior
                aborted = posterior == null
            }
            iter += 1
        }
        return result
    }

    private fun runSingleEpIteration(
        state: SequentialEpBuffers,
        pairs: List<Pair<Int, Int>>,
        nItems: Int,
        alpha: Double,
    ): Double? {
        val tauOld = state.tau.copyOf()
        val nuOld = state.nu.copyOf()
        val swept = runEpSweep(state, pairs, tauOld, nuOld)
        val factored =
            if (swept) {
                val sys = state.workspace.sys
                state.prec.copyInto(sys)
                for (d in 0 until nItems) {
                    sys[d * nItems + d] += alpha
                }
                state.workspace.factorInvertAndSolve(state.cov, state.xs, state.mean)
            } else {
                false
            }
        return if (factored) maxFiniteSiteDelta(state.tau, tauOld, state.nu, nuOld) else null
    }

    private fun extractValidPosterior(
        state: SequentialEpBuffers,
        nItems: Int,
    ): Pair<DoubleArray, DoubleArray>? {
        val variances = DoubleArray(nItems) { k -> state.cov[k * nItems + k] }
        val valid = state.mean.all { it.isFinite() } && variances.all { it.isFinite() && it >= 0.0 }
        return if (valid) state.mean to variances else null
    }

    private fun runEpSweep(
        state: SequentialEpBuffers,
        pairs: List<Pair<Int, Int>>,
        tauOld: DoubleArray,
        nuOld: DoubleArray,
    ): Boolean = pairs.indices.all { i -> updateSingleFactor(state, i, pairs[i], tauOld, nuOld) }

    private fun updateSingleFactor(
        state: SequentialEpBuffers,
        index: Int,
        pair: Pair<Int, Int>,
        tauOld: DoubleArray,
        nuOld: DoubleArray,
    ): Boolean {
        val (a, b) = pair
        val n = state.nItems
        val lo = min(a, b)
        val hi = if (a <= b) b else a
        val fVar = state.cov[a * n + a] + state.cov[b * n + b] - 2.0 * state.cov[lo * n + hi]
        val fMean = state.mean[a] - state.mean[b]
        val scratch = state.scratch
        if (!computeSiteMomentsInto(fVar, fMean, state.tau[index], state.nu[index], scratch)) {
            return false
        }
        val deltaTau = scratch.siteTHat - tauOld[index]
        val deltaNu = scratch.siteNHat - nuOld[index]
        return if (deltaTau.isFinite() && deltaNu.isFinite()) {
            state.tau[index] = scratch.siteTHat
            state.nu[index] = scratch.siteNHat
            applyFactorDelta(
                state = state,
                a = a,
                b = b,
                fVar = scratch.siteFVar,
                fMean = scratch.siteFMean,
                deltaTau = deltaTau,
                deltaNu = deltaNu,
            )
        } else {
            false
        }
    }

    private fun allFinite(a: Double, b: Double, c: Double, d: Double): Boolean =
        a.isFinite() && b.isFinite() && c.isFinite() && d.isFinite()

    @Suppress("LongParameterList")
    private fun applyFactorDelta(
        state: SequentialEpBuffers,
        a: Int,
        b: Int,
        fVar: Double,
        fMean: Double,
        deltaTau: Double,
        deltaNu: Double,
    ): Boolean {
        val n = state.nItems
        state.prec[a * n + a] += deltaTau
        state.prec[a * n + b] -= deltaTau
        state.prec[b * n + a] -= deltaTau
        state.prec[b * n + b] += deltaTau
        state.xs[a] += deltaNu
        state.xs[b] -= deltaNu
        if (abs(deltaTau) == 0.0 && abs(deltaNu) == 0.0) return true
        computeDiffColUpper(state.cov, state.diffCol, a, b, n)
        val scale = applyRankOneScale(state, fVar, deltaTau)
        val ok = scale != null
        if (scale != null) {
            val meanStep = if (scale == 0.0) deltaNu else deltaNu + scale * (fMean + deltaNu * fVar)
            for (k in 0 until n) {
                state.mean[k] += meanStep * state.diffCol[k]
            }
        }
        return ok
    }

    private fun applyRankOneScale(
        state: SequentialEpBuffers,
        fVar: Double,
        deltaTau: Double,
    ): Double? {
        if (abs(deltaTau) == 0.0) return 0.0
        val denom = 1.0 + deltaTau * fVar
        if (!denom.isFinite() || denom <= MACHINE_EPSILON) return null
        val scale = -deltaTau / denom
        rankOneUpdateUpper(state.cov, state.diffCol, state.nItems, scale)
        return scale
    }

    private fun computeDiffColUpper(
        cov: DoubleArray,
        diffCol: DoubleArray,
        a: Int,
        b: Int,
        nItems: Int,
    ) {
        for (k in 0 until a) {
            diffCol[k] = cov[k * nItems + a]
        }
        val aOff = a * nItems
        for (k in a until nItems) {
            diffCol[k] = cov[aOff + k]
        }
        for (k in 0 until b) {
            diffCol[k] -= cov[k * nItems + b]
        }
        val bOff = b * nItems
        for (k in b until nItems) {
            diffCol[k] -= cov[bOff + k]
        }
    }

    private fun rankOneUpdateUpper(
        cov: DoubleArray,
        diffCol: DoubleArray,
        nItems: Int,
        scale: Double,
    ) {
        for (r in 0 until nItems) {
            val dr = diffCol[r]
            if (dr == 0.0) continue
            val sr = scale * dr
            val rowOffset = r * nItems
            for (c in r until nItems) {
                cov[rowOffset + c] += sr * diffCol[c]
            }
        }
    }

    private fun maxFiniteVecDelta(cur: DoubleArray, prev: DoubleArray): Double? {
        var maxDiff = 0.0
        var valid = true
        for (i in cur.indices) {
            val c = cur[i]
            val p = prev[i]
            val diff = abs(c - p)
            if (!c.isFinite() || !p.isFinite() || !diff.isFinite()) {
                valid = false
                break
            }
            if (diff > maxDiff) maxDiff = diff
        }
        return if (valid) maxDiff else null
    }

    internal fun maxFiniteSiteDelta(
        tau: DoubleArray,
        tauOld: DoubleArray,
        nu: DoubleArray,
        nuOld: DoubleArray,
    ): Double? {
        var maxDiff = 0.0
        var valid = true
        for (i in tau.indices) {
            val dt = abs(tau[i] - tauOld[i])
            val dn = abs(nu[i] - nuOld[i])
            val ok = allFinite(tau[i], tauOld[i], nu[i], nuOld[i]) && dt.isFinite() && dn.isFinite()
            if (!ok) {
                valid = false
                break
            }
            if (dt > maxDiff) maxDiff = dt
            if (dn > maxDiff) maxDiff = dn
        }
        return if (valid) maxDiff else null
    }

    fun matchMomentsLogit(meanCav: Double, covCav: Double): Triple<Double, Double, Double> =
        EpMomentMath.matchMomentsLogit(meanCav, covCav)

    fun codyErfc(x: Double): Double = EpMomentMath.codyErfc(x)
}
