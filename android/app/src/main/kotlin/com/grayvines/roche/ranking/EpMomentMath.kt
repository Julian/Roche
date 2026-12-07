@file:Suppress("MagicNumber", "TooManyFunctions")

package com.grayvines.roche.ranking

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

internal class EpMomentScratch {
    var logpart: Double = 0.0
    var dlogpart: Double = 0.0
    var d2logpart: Double = 0.0

    internal var phiRes: Double = 0.0
    internal var phiDRes: Double = 0.0
    internal var probitP1: Double = 0.0
    internal var probitP2: Double = 0.0
    internal var probitP3: Double = 0.0

    internal val arr1: DoubleArray = DoubleArray(5)
    internal val arr2: DoubleArray = DoubleArray(5)
    internal val arr3: DoubleArray = DoubleArray(5)

    // Reusable site-moment outputs for zero-allocation EP sweeps.
    internal var siteFVar: Double = 0.0
    internal var siteFMean: Double = 0.0
    internal var siteTHat: Double = 0.0
    internal var siteNHat: Double = 0.0
}

internal object EpMomentMath {
    internal val SQRT2: Double = sqrt(2.0)
    private const val SQRT_2_OVER_PI: Double = 0.7978845608028654
    private const val SQRT_2PI: Double = 2.5066282746310002
    private val LN_2: Double = ln(2.0)
    private const val ASYMPTOTIC_TAIL_SHORT_CIRCUIT: Double = 1e-15

    private val LOG_PHI_CS =
        doubleArrayOf(
            0.00048204,
            -0.00142906,
            0.0013200243174,
            0.0009461589032,
            -0.0045563339802,
            0.00556964649138,
            0.00125993961762116,
            -0.01621575378835404,
            0.02629651521057465,
            -0.001829764677455021,
            2.0 * (1.0 - PI / 3.0),
            (4.0 - PI) / 3.0,
            1.0,
            1.0,
        )

    private val LOG_PHI_RS =
        doubleArrayOf(
            1.275366644729966,
            5.019049726784267,
            6.16020985310963,
            7.409740605964742,
            2.978865626393993,
        )

    private val LOG_PHI_QS =
        doubleArrayOf(
            2.260528520767327,
            9.396034016235054,
            12.048951927855129,
            17.081440747466004,
            9.608965327192788,
            3.369075206982753,
        )

    private val LOGIT_LAMBDAS =
        doubleArrayOf(
            SQRT2 * 0.44,
            SQRT2 * 0.41,
            SQRT2 * 0.40,
            SQRT2 * 0.39,
            SQRT2 * 0.36,
        )

    private val LOGIT_CS =
        doubleArrayOf(
            1.146480988574439e2,
            -1.508871030070582e3,
            2.676085036831241e3,
            -1.356294962039222e3,
            7.54328564211185e1,
        )

    private val ERFC_A =
        doubleArrayOf(
            3.1611237438705656,
            1.1386415415105016e2,
            3.77485237685302e2,
            3.2093775891384695e3,
            1.8577770618460315e-1,
        )

    private val ERFC_B =
        doubleArrayOf(
            2.360129095234412e1,
            2.4402463793444417e2,
            1.2826165260773723e3,
            2.844236833439171e3,
        )

    private val ERFC_C =
        doubleArrayOf(
            5.641884969886701e-1,
            8.883149794388376,
            6.611919063714163e1,
            2.986351381974001e2,
            8.81952221241769e2,
            1.7120476126340706e3,
            2.0510783778260715e3,
            1.2303393547979972e3,
            2.1531153547440385e-8,
        )

    private val ERFC_D =
        doubleArrayOf(
            1.5744926110709835e1,
            1.176939508913125e2,
            5.371811018620099e2,
            1.6213895745666902e3,
            3.2907992357334596e3,
            4.362619090143247e3,
            3.4393676741437216e3,
            1.2303393548037494e3,
        )

    private val ERFC_P =
        doubleArrayOf(
            3.0532663496123234e-1,
            3.6034489994980444e-1,
            1.2578172611122925e-1,
            1.608378514874228e-2,
            6.587491615298378e-4,
            1.6315387137302098e-2,
        )

    private val ERFC_Q =
        doubleArrayOf(
            2.568520192289822,
            1.8729528499234605,
            5.279051029514284e-1,
            6.051834131244132e-2,
            2.335204976268692e-3,
        )

    private fun logPhiInto(z: Double, scratch: EpMomentScratch) {
        when {
            z * z < 0.0492 -> {
                val coef = -z / SQRT_2PI
                var acc = 0.0
                for (c in LOG_PHI_CS) {
                    acc = coef * (c + acc)
                }
                val res = -2.0 * acc - LN_2
                scratch.phiRes = res
                scratch.phiDRes = exp(-z * z / 2.0 - res) / SQRT_2PI
            }
            z < -11.3137 -> {
                var num = 0.5641895835477551
                for (r in LOG_PHI_RS) {
                    num = -z * num / SQRT2 + r
                }
                var den = 1.0
                for (q in LOG_PHI_QS) {
                    den = -z * den / SQRT2 + q
                }
                scratch.phiRes = ln(num / (2.0 * den)) - z * z / 2.0
                scratch.phiDRes = abs(den / num) * SQRT_2_OVER_PI
            }
            else -> {
                val cdf = 0.5 * codyErfc(-z / SQRT2)
                val res = ln(cdf)
                scratch.phiRes = res
                scratch.phiDRes = exp(-z * z / 2.0 - res) / SQRT_2PI
            }
        }
    }

    private fun matchMomentsProbitInto(meanCav: Double, covCav: Double, scratch: EpMomentScratch) {
        val s = sqrt(1.0 + covCav)
        val z = meanCav / s
        logPhiInto(z, scratch)
        val v = scratch.phiDRes
        scratch.probitP1 = scratch.phiRes
        scratch.probitP2 = v / s
        scratch.probitP3 = -v * (z + v) / (1.0 + covCav)
    }

    private fun evaluateProbitMixtureInto(
        meanCav: Double,
        covCav: Double,
        scratch: EpMomentScratch,
    ): Boolean {
        val arr1 = scratch.arr1
        val arr2 = scratch.arr2
        val arr3 = scratch.arr3
        var maxA1 = Double.NEGATIVE_INFINITY
        for (i in 0 until 5) {
            val lam = LOGIT_LAMBDAS[i]
            matchMomentsProbitInto(lam * meanCav, lam * lam * covCav, scratch)
            val p1 = scratch.probitP1
            arr1[i] = p1
            arr2[i] = scratch.probitP2
            arr3[i] = scratch.probitP3
            if (p1 > maxA1) maxA1 = p1
        }
        var denom = 0.0
        var num1 = 0.0
        var num2 = 0.0
        for (i in 0 until 5) {
            val w = exp(arr1[i] - maxA1) * LOGIT_CS[i]
            val lam = LOGIT_LAMBDAS[i]
            denom += w
            num1 += w * arr2[i] * lam
            num2 += w * (arr2[i] * arr2[i] + arr3[i]) * lam * lam
        }
        if (!denom.isFinite() || denom <= 0.0) return false
        val logpart1 = maxA1 + ln(denom)
        val dlogpart1 = num1 / denom
        scratch.probitP1 = logpart1
        scratch.probitP2 = dlogpart1
        scratch.probitP3 = num2 / denom - dlogpart1 * dlogpart1
        return true
    }

    fun matchMomentsLogitInto(meanCav: Double, covCav: Double, out: EpMomentScratch) {
        val exponent = -10.0 * (abs(meanCav) - 196.0 / 200.0 * covCav - 4.0)
        var lambd = 0.0
        var logpart2 = 0.0
        var dlogpart2 = 0.0
        if (exponent < 500.0) {
            lambd = 1.0 / (1.0 + exp(exponent))
            val lp2Raw = min(covCav / 2.0 - abs(meanCav), -0.1)
            if (meanCav > 0.0) {
                logpart2 = ln(1.0 - exp(lp2Raw))
            } else {
                logpart2 = lp2Raw
                dlogpart2 = 1.0
            }
        }
        if (1.0 - lambd < ASYMPTOTIC_TAIL_SHORT_CIRCUIT) {
            writeLogitOut(out, logpart2, dlogpart2, 0.0)
        } else if (evaluateProbitMixtureInto(meanCav, covCav, out)) {
            writeLogitOut(
                out,
                (1.0 - lambd) * out.probitP1 + lambd * logpart2,
                (1.0 - lambd) * out.probitP2 + lambd * dlogpart2,
                (1.0 - lambd) * out.probitP3,
            )
        } else if (lambd > 0.0) {
            writeLogitOut(out, logpart2, dlogpart2, 0.0)
        } else {
            writeLogitOut(out, Double.NaN, Double.NaN, Double.NaN)
        }
    }

    private fun writeLogitOut(
        out: EpMomentScratch,
        logpart: Double,
        dlogpart: Double,
        d2logpart: Double,
    ) {
        out.logpart = logpart
        out.dlogpart = dlogpart
        out.d2logpart = d2logpart
    }

    fun matchMomentsLogit(meanCav: Double, covCav: Double): Triple<Double, Double, Double> {
        val scratch = EpMomentScratch()
        matchMomentsLogitInto(meanCav, covCav, scratch)
        return Triple(scratch.logpart, scratch.dlogpart, scratch.d2logpart)
    }

    fun codyErfc(x: Double): Double {
        if (x.isNaN()) return Double.NaN
        val ax = abs(x)
        if (ax <= 0.46875) {
            return 1.0 - codyErfNearZero(x, ax)
        }
        val res =
            when {
                ax <= 4.0 -> codyErfcMid(ax)
                ax >= 26.55 -> 0.0
                else -> codyErfcTail(ax)
            }
        return if (x < 0.0) 2.0 - res else res
    }

    private fun codyErfNearZero(x: Double, ax: Double): Double {
        val ysq = ax * ax
        var xnum = ERFC_A[4] * ysq
        var xden = ysq
        for (i in 0 until 3) {
            xnum = (xnum + ERFC_A[i]) * ysq
            xden = (xden + ERFC_B[i]) * ysq
        }
        return x * (xnum + ERFC_A[3]) / (xden + ERFC_B[3])
    }

    private fun codyErfcMid(ax: Double): Double {
        var xnum = ERFC_C[8] * ax
        var xden = ax
        for (i in 0 until 7) {
            xnum = (xnum + ERFC_C[i]) * ax
            xden = (xden + ERFC_D[i]) * ax
        }
        val ratio = (xnum + ERFC_C[7]) / (xden + ERFC_D[7])
        val ysq = floor(ax * 16.0) / 16.0
        val del = (ax - ysq) * (ax + ysq)
        return exp(-ysq * ysq) * exp(-del) * ratio
    }

    private fun codyErfcTail(ax: Double): Double {
        val ysq = 1.0 / (ax * ax)
        var xnum = ERFC_P[5] * ysq
        var xden = ysq
        for (i in 0 until 4) {
            xnum = (xnum + ERFC_P[i]) * ysq
            xden = (xden + ERFC_Q[i]) * ysq
        }
        val ratio = ysq * (xnum + ERFC_P[4]) / (xden + ERFC_Q[4])
        val scaled = (0.5641895835477563 - ratio) / ax
        val ysqHi = floor(ax * 16.0) / 16.0
        val del = (ax - ysqHi) * (ax + ysqHi)
        return exp(-ysqHi * ysqHi) * exp(-del) * scaled
    }
}
