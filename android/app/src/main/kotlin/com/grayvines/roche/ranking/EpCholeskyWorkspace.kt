package com.grayvines.roche.ranking

import kotlin.math.sqrt

/**
 * Reusable scratch buffers for repeated Cholesky factorizations, linear solves, and upper-triangle
 * covariance inversions across Expectation Propagation sweeps.
 */
internal class EpCholeskyWorkspace(private val n: Int) {
    val sys: DoubleArray = DoubleArray(n * n)
    private val low: DoubleArray = DoubleArray(n * n)
    private val invLowT: DoubleArray = DoubleArray(n * n)

    /**
     * Factors lower-triangle [sys] = L * L^T, solves L * L^T * [meanOut] = [xs], and computes
     * L^{-T} into internal transposed storage. Returns false if [sys] is not SPD.
     */
    fun factorSolveAndInvertL(xs: DoubleArray, meanOut: DoubleArray): Boolean {
        if (!choleskyDecompose()) return false
        solveMeanFromCholesky(xs, meanOut)
        invertLowerTransposed()
        return true
    }

    /** Writes diagonal entries (sys^{-1})_{i,i} into [diagOut] from L^{-T} in O(n^2). */
    fun writeDiagCov(diagOut: DoubleArray) {
        for (i in 0 until n) {
            val rowOff = i * n
            var sum = 0.0
            for (k in i until n) {
                val v = invLowT[rowOff + k]
                sum += v * v
            }
            diagOut[i] = sum
        }
    }

    /**
     * Writes off-diagonal entries (sys^{-1})_{lo, hi} for unique undirected edges `lo < hi` into
     * [edgeOut] from L^{-T} in O(edges * n).
     */
    fun writeEdgeCovs(edgeLo: IntArray, edgeHi: IntArray, edgeOut: DoubleArray) {
        for (idx in edgeLo.indices) {
            val lo = edgeLo[idx]
            val hi = edgeHi[idx]
            val loOff = lo * n
            val hiOff = hi * n
            var sum = 0.0
            for (k in hi until n) {
                sum += invLowT[loOff + k] * invLowT[hiOff + k]
            }
            edgeOut[idx] = sum
        }
    }

    /**
     * Factors lower-triangle [sys] = L * L^T, solves L * L^T * [meanOut] = [xs], and writes the
     * upper triangle of sys^{-1} into [covUpperOut]. Returns false if [sys] is not SPD.
     */
    fun factorInvertAndSolve(
        covUpperOut: DoubleArray,
        xs: DoubleArray,
        meanOut: DoubleArray,
    ): Boolean {
        if (!factorSolveAndInvertL(xs, meanOut)) return false
        multiplyUpperCovariance(covUpperOut)
        return true
    }

    private fun choleskyDecompose(): Boolean {
        for (i in 0 until n) {
            val rowIOff = i * n
            for (j in 0..i) {
                val rowJOff = j * n
                var sum = sys[rowIOff + j]
                for (k in 0 until j) {
                    sum -= low[rowIOff + k] * low[rowJOff + k]
                }
                if (i == j) {
                    if (sum <= 0.0 || !sum.isFinite()) return false
                    low[rowIOff + i] = sqrt(sum)
                } else {
                    low[rowIOff + j] = sum / low[rowJOff + j]
                }
            }
        }
        return true
    }

    private fun solveMeanFromCholesky(xs: DoubleArray, meanOut: DoubleArray) {
        for (i in 0 until n) {
            val rowOff = i * n
            var sum = xs[i]
            for (k in 0 until i) {
                sum -= low[rowOff + k] * meanOut[k]
            }
            meanOut[i] = sum / low[rowOff + i]
        }
        for (i in n - 1 downTo 0) {
            var sum = meanOut[i]
            for (k in i + 1 until n) {
                sum -= low[k * n + i] * meanOut[k]
            }
            meanOut[i] = sum / low[i * n + i]
        }
    }

    private fun invertLowerTransposed() {
        for (col in 0 until n) {
            val colOff = col * n
            invLowT[colOff + col] = 1.0 / low[colOff + col]
            for (row in col + 1 until n) {
                val rowOff = row * n
                var sum = 0.0
                for (k in col until row) {
                    sum += low[rowOff + k] * invLowT[colOff + k]
                }
                invLowT[colOff + row] = -sum / low[rowOff + row]
            }
        }
    }

    private fun multiplyUpperCovariance(covUpperOut: DoubleArray) {
        for (i in 0 until n) {
            val rowIOff = i * n
            for (j in i until n) {
                val rowJOff = j * n
                var sum = 0.0
                for (k in j until n) {
                    sum += invLowT[rowIOff + k] * invLowT[rowJOff + k]
                }
                covUpperOut[rowIOff + j] = sum
            }
        }
    }
}
