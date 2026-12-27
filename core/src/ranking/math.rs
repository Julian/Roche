pub(super) const SQRT2: f64 = std::f64::consts::SQRT_2;
const SQRT_2_OVER_PI: f64 = 0.797_884_560_802_865_4;
const SQRT_2PI: f64 = 2.506_628_274_631_000_2;

const LOG_PHI_CS: [f64; 14] = [
    0.000_482_04,
    -0.001_429_06,
    0.001_320_024_317_4,
    0.000_946_158_903_2,
    -0.004_556_333_980_2,
    0.005_569_646_491_38,
    0.001_259_939_617_621_16,
    -0.016_215_753_788_354_04,
    0.026_296_515_210_574_65,
    -0.001_829_764_677_455_021,
    2.0 * (1.0 - std::f64::consts::PI / 3.0),
    (4.0 - std::f64::consts::PI) / 3.0,
    1.0,
    1.0,
];

const LOG_PHI_RS: [f64; 5] = [
    1.275_366_644_729_966,
    5.019_049_726_784_267,
    6.160_209_853_109_63,
    7.409_740_605_964_742,
    2.978_865_626_393_993,
];

const LOG_PHI_QS: [f64; 6] = [
    2.260_528_520_767_327,
    9.396_034_016_235_054,
    12.048_951_927_855_129,
    17.081_440_747_466_004,
    9.608_965_327_192_788,
    3.369_075_206_982_753,
];

const LOGIT_LAMBDAS: [f64; 5] =
    [SQRT2 * 0.44, SQRT2 * 0.41, SQRT2 * 0.40, SQRT2 * 0.39, SQRT2 * 0.36];

const LOGIT_CS: [f64; 5] = [
    1.146_480_988_574_439e2,
    -1.508_871_030_070_582e3,
    2.676_085_036_831_241e3,
    -1.356_294_962_039_222e3,
    7.543_285_642_111_85e1,
];

pub(super) fn max_finite_vec_delta(cur: &[f64], prev: &[f64]) -> Option<f64> {
    let mut max_delta = 0.0_f64;
    for (&x, &y) in cur.iter().zip(prev) {
        if !x.is_finite() || !y.is_finite() {
            return None;
        }
        let diff = (x - y).abs();
        if !diff.is_finite() {
            return None;
        }
        if diff > max_delta {
            max_delta = diff;
        }
    }
    Some(max_delta)
}

pub(super) fn max_finite_site_delta(
    tau: &[f64],
    tau_old: &[f64],
    nu: &[f64],
    nu_old: &[f64],
) -> Option<f64> {
    Some(max_finite_vec_delta(tau, tau_old)?.max(max_finite_vec_delta(nu, nu_old)?))
}

/// Reusable scratch buffers for repeated Cholesky factorizations and inversions across EP sweeps.
pub(super) struct CholeskyWorkspace {
    n: usize,
    sys: Vec<f64>,
    low: Vec<f64>,
    inv_low_t: Vec<f64>,
}

impl CholeskyWorkspace {
    pub(super) fn new(n: usize) -> Self {
        let len = n * n;
        Self { n, sys: vec![0.0; len], low: vec![0.0; len], inv_low_t: vec![0.0; len] }
    }

    pub(super) fn sys_mut(&mut self) -> &mut [f64] {
        &mut self.sys
    }

    /// Computes the Cholesky factor `L` of `self.sys` (reading only its lower triangle), solves
    /// `self.sys * mean_out = xs` in `O(n^2)`, and computes `L^{-T}` into internal transposed
    /// storage so subsequent covariance dot products read contiguous slices.
    #[allow(clippy::needless_range_loop)]
    pub(super) fn factor_solve_and_invert_l(&mut self, xs: &[f64], mean_out: &mut [f64]) -> bool {
        let n = self.n;
        debug_assert_eq!(self.sys.len(), n * n);
        debug_assert_eq!(xs.len(), n);
        debug_assert_eq!(mean_out.len(), n);

        // 1. Cholesky decomposition: sys = L * L^T (lower triangle of `self.low`).
        for i in 0..n {
            let row_i_off = i * n;
            for j in 0..=i {
                let row_j_off = j * n;
                let mut sum = self.sys[row_i_off + j];
                if j > 0 {
                    let (lo_part, hi_part) = self.low.split_at(row_i_off);
                    let row_i = &hi_part[..j];
                    let row_j = if i == j { row_i } else { &lo_part[row_j_off..row_j_off + j] };
                    for k in 0..j {
                        sum -= row_i[k] * row_j[k];
                    }
                }
                if i == j {
                    if sum <= 0.0 || !sum.is_finite() {
                        return false;
                    }
                    self.low[row_i_off + i] = sum.sqrt();
                } else {
                    self.low[row_i_off + j] = sum / self.low[row_j_off + j];
                }
            }
        }

        // 2. Solve `L * L^T * mean = xs` in O(n^2) using `self.low`.
        for i in 0..n {
            let row_i = &self.low[i * n..i * n + i];
            let mut sum = xs[i];
            for k in 0..i {
                sum -= row_i[k] * mean_out[k];
            }
            mean_out[i] = sum / self.low[i * n + i];
        }
        for i in (0..n).rev() {
            let mut sum = mean_out[i];
            for k in (i + 1)..n {
                sum -= self.low[k * n + i] * mean_out[k];
            }
            mean_out[i] = sum / self.low[i * n + i];
        }

        // 3. Invert `L` into transposed storage `inv_low_t[col * n + row] = (L^{-1})_{row, col}`
        // so both triangular inversion and `L^{-T} L^{-1}` read contiguous row-major slices.
        for col in 0..n {
            let col_off = col * n;
            self.inv_low_t[col_off + col] = 1.0 / self.low[col_off + col];
            for row in (col + 1)..n {
                let low_row = &self.low[row * n + col..row * n + row];
                let inv_col = &self.inv_low_t[col_off + col..col_off + row];
                let mut sum = 0.0;
                for k in 0..low_row.len() {
                    sum += low_row[k] * inv_col[k];
                }
                self.inv_low_t[col_off + row] = -sum / self.low[row * n + row];
            }
        }
        true
    }

    /// Writes the diagonal entries `(sys^{-1})_{i, i}` using the `L^{-T}` computed by the most
    /// recent successful [`Self::factor_solve_and_invert_l`] call (`O(n^2)`).
    #[allow(clippy::needless_range_loop)]
    pub(super) fn write_diag_cov(&self, diag_out: &mut [f64]) {
        let n = self.n;
        debug_assert_eq!(diag_out.len(), n);
        for i in 0..n {
            let tail = &self.inv_low_t[i * n + i..(i + 1) * n];
            let mut sum = 0.0;
            for &v in tail {
                sum += v * v;
            }
            diag_out[i] = sum;
        }
    }

    /// Writes the off-diagonal covariance entries `(sys^{-1})_{lo, hi}` for each unique undirected
    /// edge `(lo, hi)` (`lo < hi`) using `L^{-T}` (`O(edges.len() * n)`).
    #[allow(clippy::needless_range_loop)]
    pub(super) fn write_edge_covs(&self, edges: &[(usize, usize)], edge_out: &mut [f64]) {
        let n = self.n;
        debug_assert_eq!(edges.len(), edge_out.len());
        for (idx, &(lo, hi)) in edges.iter().enumerate() {
            debug_assert!(lo < hi && hi < n);
            let tail_lo = &self.inv_low_t[lo * n + hi..(lo + 1) * n];
            let tail_hi = &self.inv_low_t[hi * n + hi..(hi + 1) * n];
            let mut sum = 0.0;
            for k in 0..tail_hi.len() {
                sum += tail_lo[k] * tail_hi[k];
            }
            edge_out[idx] = sum;
        }
    }

    /// Computes the Cholesky factor `L` of `self.sys`, solves `self.sys * mean_out = xs`, and
    /// writes the upper triangle of `self.sys^{-1}` into `cov_out`.
    #[allow(clippy::needless_range_loop)]
    pub(super) fn factor_invert_and_solve(
        &mut self,
        cov_out: &mut [f64],
        xs: &[f64],
        mean_out: &mut [f64],
    ) -> bool {
        if !self.factor_solve_and_invert_l(xs, mean_out) {
            return false;
        }
        let n = self.n;
        debug_assert_eq!(cov_out.len(), n * n);

        // 4. Form the upper triangle of `cov = L^{-T} L^{-1}`.
        for i in 0..n {
            let row_i = &self.inv_low_t[i * n..(i + 1) * n];
            for j in i..n {
                let row_j = &self.inv_low_t[j * n..(j + 1) * n];
                let mut sum = 0.0;
                let tail_i = &row_i[j..];
                let tail_j = &row_j[j..];
                for k in 0..tail_i.len() {
                    sum += tail_i[k] * tail_j[k];
                }
                cov_out[i * n + j] = sum;
            }
        }
        true
    }
}

fn log_phi(z: f64) -> (f64, f64) {
    if z * z < 0.0492 {
        let coef = -z / SQRT_2PI;
        let val = LOG_PHI_CS.iter().fold(0.0, |acc, &c| coef * (c + acc));
        let res = -2.0 * val - std::f64::consts::LN_2;
        let dres = (-(z * z) / 2.0 - res).exp() / SQRT_2PI;
        (res, dres)
    } else if z < -11.3137 {
        let num = LOG_PHI_RS.iter().fold(0.564_189_583_547_755_1, |acc, &r| -z * acc / SQRT2 + r);
        let den = LOG_PHI_QS.iter().fold(1.0, |acc, &q| -z * acc / SQRT2 + q);
        let res = (num / (2.0 * den)).ln() - (z * z) / 2.0;
        let dres = (den / num).abs() * SQRT_2_OVER_PI;
        (res, dres)
    } else {
        let cdf = 0.5 * cody_erfc(-z / SQRT2);
        let res = cdf.ln();
        let dres = (-(z * z) / 2.0 - res).exp() / SQRT_2PI;
        (res, dres)
    }
}

fn match_moments_probit(mean_cav: f64, cov_cav: f64) -> (f64, f64, f64) {
    let s = (1.0 + cov_cav).sqrt();
    let z = mean_cav / s;
    let (logpart, val) = log_phi(z);
    let dlogpart = val / s;
    let d2logpart = -val * (z + val) / (1.0 + cov_cav);
    (logpart, dlogpart, d2logpart)
}

pub(super) fn match_moments_logit(mean_cav: f64, cov_cav: f64) -> (f64, f64, f64) {
    let exponent = -10.0 * (mean_cav.abs() - (196.0 / 200.0) * cov_cav - 4.0);
    let (lambd, logpart2, dlogpart2, d2logpart2) = if exponent < 500.0 {
        let l = 1.0 / (1.0 + exponent.exp());
        let lp2_raw = (cov_cav / 2.0 - mean_cav.abs()).min(-0.1);
        if mean_cav > 0.0 {
            (l, (1.0 - lp2_raw.exp()).ln(), 0.0, 0.0)
        } else {
            (l, lp2_raw, 1.0, 0.0)
        }
    } else {
        (0.0, 0.0, 0.0, 0.0)
    };

    if 1.0 - lambd < 1e-15 {
        return (logpart2, dlogpart2, d2logpart2);
    }

    let mut arr1 = [0.0; 5];
    let mut arr2 = [0.0; 5];
    let mut arr3 = [0.0; 5];
    for (i, &lam) in LOGIT_LAMBDAS.iter().enumerate() {
        let (p1, p2, p3) = match_moments_probit(lam * mean_cav, lam * lam * cov_cav);
        arr1[i] = p1;
        arr2[i] = p2;
        arr3[i] = p3;
    }

    let max_a1 = arr1.iter().copied().fold(f64::NEG_INFINITY, f64::max);
    let mut exps = [0.0; 5];
    for i in 0..5 {
        exps[i] = (arr1[i] - max_a1).exp();
    }

    let mut denom = 0.0;
    let mut num1 = 0.0;
    let mut num2 = 0.0;
    for i in 0..5 {
        let w = exps[i] * LOGIT_CS[i];
        let lam = LOGIT_LAMBDAS[i];
        denom += w;
        num1 += w * arr2[i] * lam;
        num2 += w * (arr2[i] * arr2[i] + arr3[i]) * lam * lam;
    }

    if !denom.is_finite() || denom <= 0.0 {
        return if lambd > 0.0 {
            (logpart2, dlogpart2, d2logpart2)
        } else {
            (f64::NAN, f64::NAN, f64::NAN)
        };
    }

    let logpart1 = max_a1 + denom.ln();
    let dlogpart1 = num1 / denom;
    let d2logpart1 = (num2 / denom) - (dlogpart1 * dlogpart1);

    let logpart = (1.0 - lambd) * logpart1 + lambd * logpart2;
    let dlogpart = (1.0 - lambd) * dlogpart1 + lambd * dlogpart2;
    let d2logpart = (1.0 - lambd) * d2logpart1 + lambd * d2logpart2;
    (logpart, dlogpart, d2logpart)
}

/// W. J. Cody (1969) IEEE-754 rational Chebyshev approximation for `erfc(x)`.
#[must_use]
pub(super) fn cody_erfc(x: f64) -> f64 {
    const A: [f64; 5] = [
        3.161_123_743_870_565_6,
        1.138_641_541_510_501_6e2,
        3.774_852_376_853_02e2,
        3.209_377_589_138_469_5e3,
        1.857_777_061_846_031_5e-1,
    ];
    const B: [f64; 4] = [
        2.360_129_095_234_412e1,
        2.440_246_379_344_441_7e2,
        1.282_616_526_077_372_3e3,
        2.844_236_833_439_171e3,
    ];
    const C: [f64; 9] = [
        5.641_884_969_886_701e-1,
        8.883_149_794_388_376,
        6.611_919_063_714_163e1,
        2.986_351_381_974_001e2,
        8.819_522_212_417_69e2,
        1.712_047_612_634_070_6e3,
        2.051_078_377_826_071_5e3,
        1.230_339_354_797_997_2e3,
        2.153_115_354_744_038_5e-8,
    ];
    const D: [f64; 8] = [
        1.574_492_611_070_983_5e1,
        1.176_939_508_913_125e2,
        5.371_811_018_620_099e2,
        1.621_389_574_566_690_2e3,
        3.290_799_235_733_459_6e3,
        4.362_619_090_143_247e3,
        3.439_367_674_143_721_6e3,
        1.230_339_354_803_749_4e3,
    ];
    const P: [f64; 6] = [
        3.053_266_349_612_323_4e-1,
        3.603_448_999_498_044_4e-1,
        1.257_817_261_112_292_5e-1,
        1.608_378_514_874_228e-2,
        6.587_491_615_298_378e-4,
        1.631_538_713_730_209_8e-2,
    ];
    const Q: [f64; 5] = [
        2.568_520_192_289_822,
        1.872_952_849_923_460_5,
        5.279_051_029_514_284e-1,
        6.051_834_131_244_132e-2,
        2.335_204_976_268_692e-3,
    ];

    if x.is_nan() {
        return f64::NAN;
    }
    let ax = x.abs();
    if ax <= 0.46875 {
        let ysq = ax * ax;
        let mut xnum = A[4] * ysq;
        let mut xden = ysq;
        for i in 0..3 {
            xnum = (xnum + A[i]) * ysq;
            xden = (xden + B[i]) * ysq;
        }
        let erf_val = x * (xnum + A[3]) / (xden + B[3]);
        return 1.0 - erf_val;
    }

    let res = if ax <= 4.0 {
        let mut xnum = C[8] * ax;
        let mut xden = ax;
        for i in 0..7 {
            xnum = (xnum + C[i]) * ax;
            xden = (xden + D[i]) * ax;
        }
        let ratio = (xnum + C[7]) / (xden + D[7]);
        let ysq = (ax * 16.0).floor() / 16.0;
        let del = (ax - ysq) * (ax + ysq);
        (-ysq * ysq).exp() * (-del).exp() * ratio
    } else if ax >= 26.55 {
        0.0
    } else {
        let ysq = 1.0 / (ax * ax);
        let mut xnum = P[5] * ysq;
        let mut xden = ysq;
        for i in 0..4 {
            xnum = (xnum + P[i]) * ysq;
            xden = (xden + Q[i]) * ysq;
        }
        let ratio = ysq * (xnum + P[4]) / (xden + Q[4]);
        let scaled = (0.564_189_583_547_756_3 - ratio) / ax;
        let ysq_hi = (ax * 16.0).floor() / 16.0;
        let del = (ax - ysq_hi) * (ax + ysq_hi);
        (-ysq_hi * ysq_hi).exp() * (-del).exp() * scaled
    };

    if x < 0.0 { 2.0 - res } else { res }
}

/// Acklam's rational approximation for the inverse standard normal CDF `Phi^{-1}(p)`.
///
/// Relative error is `< 1.15e-9` across `(0, 1)`. Non-finite inputs return `0.0` and extreme
/// probabilities are clamped to `[1e-12, 1 - 1e-12]` so results are always finite.
#[must_use]
pub(super) fn inv_norm(p: f64) -> f64 {
    const P_LOW: f64 = 0.02425;
    const P_HIGH: f64 = 1.0 - P_LOW;
    const A: [f64; 6] = [
        -3.969_683_028_665_376e+01,
        2.209_460_984_245_205e+02,
        -2.759_285_104_469_687e+02,
        1.383_577_518_672_69e2,
        -3.066_479_806_614_716e+01,
        2.506_628_277_459_239e+00,
    ];
    const B: [f64; 5] = [
        -5.447_609_879_822_406e+01,
        1.615_858_368_580_409e+02,
        -1.556_989_798_598_866e+02,
        6.680_131_188_771_972e+01,
        -1.328_068_155_288_572e+01,
    ];
    const C: [f64; 6] = [
        -7.784_894_002_430_293e-03,
        -3.223_964_580_411_365e-01,
        -2.400_758_277_161_838e+00,
        -2.549_732_539_343_734e+00,
        4.374_664_141_464_968e+00,
        2.938_163_982_698_783e+00,
    ];
    const D: [f64; 4] = [
        7.784_695_709_041_462e-03,
        3.224_671_290_700_398e-01,
        2.445_134_137_142_996e+00,
        3.754_408_661_907_416e+00,
    ];

    if !p.is_finite() {
        return 0.0;
    }
    let pc = p.clamp(1e-12, 1.0 - 1e-12);
    if pc < P_LOW {
        let q = (-2.0 * pc.ln()).sqrt();
        (((((C[0] * q + C[1]) * q + C[2]) * q + C[3]) * q + C[4]) * q + C[5])
            / ((((D[0] * q + D[1]) * q + D[2]) * q + D[3]) * q + 1.0)
    } else if pc <= P_HIGH {
        let q = pc - 0.5;
        let r = q * q;
        (((((A[0] * r + A[1]) * r + A[2]) * r + A[3]) * r + A[4]) * r + A[5]) * q
            / (((((B[0] * r + B[1]) * r + B[2]) * r + B[3]) * r + B[4]) * r + 1.0)
    } else {
        let q = (-2.0 * (1.0 - pc).ln()).sqrt();
        -(((((C[0] * q + C[1]) * q + C[2]) * q + C[3]) * q + C[4]) * q + C[5])
            / ((((D[0] * q + D[1]) * q + D[2]) * q + D[3]) * q + 1.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn inv_norm_inverts_normal_cdf_and_handles_edges() {
        assert!((inv_norm(0.5) - 0.0).abs() <= 1e-15);
        assert!((inv_norm(f64::NAN) - 0.0).abs() <= 1e-15);
        assert!(inv_norm(0.0).is_finite() && inv_norm(0.0) < -5.0);
        assert!(inv_norm(1.0).is_finite() && inv_norm(1.0) > 5.0);

        for k in 1..100 {
            let p = f64::from(k) / 100.0;
            let z = inv_norm(p);
            let cdf = 0.5 * cody_erfc(-z / SQRT2);
            assert!((cdf - p).abs() < 1e-8, "p={p} z={z} cdf={cdf}");
            let z_sym = inv_norm(1.0 - p);
            assert!((z + z_sym).abs() < 1e-8, "asymmetry at p={p}: {z} vs {z_sym}");
        }
        // Extreme tails.
        for p in [0.001, 0.01, 0.02425, 0.97575, 0.99, 0.999] {
            let z = inv_norm(p);
            let cdf = 0.5 * cody_erfc(-z / SQRT2);
            assert!((cdf - p).abs() < 1e-8, "tail p={p} z={z} cdf={cdf}");
        }
    }
}
