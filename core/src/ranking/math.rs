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

pub(super) fn max_finite_site_delta(
    tau: &[f64],
    tau_old: &[f64],
    nu: &[f64],
    nu_old: &[f64],
) -> Option<f64> {
    let mut max_delta = 0.0_f64;
    for (&x, &y) in tau.iter().zip(tau_old).chain(nu.iter().zip(nu_old)) {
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

#[allow(clippy::needless_range_loop)]
pub(super) fn mat_vec_mul(mat: &[f64], vec_x: &[f64], out: &mut [f64], n: usize) {
    for r in 0..n {
        let row = &mat[r * n..(r + 1) * n];
        let mut sum = 0.0;
        for c in 0..n {
            sum += row[c] * vec_x[c];
        }
        out[r] = sum;
    }
}

#[allow(clippy::needless_range_loop)]
pub(super) fn cholesky_invert(mat: &[f64], n: usize) -> Option<Vec<f64>> {
    let mut low = vec![0.0; n * n];
    for i in 0..n {
        let row_i_off = i * n;
        for j in 0..=i {
            let row_j_off = j * n;
            let mut sum = mat[row_i_off + j];
            for k in 0..j {
                sum -= low[row_i_off + k] * low[row_j_off + k];
            }
            if i == j {
                if sum <= 0.0 || !sum.is_finite() {
                    return None;
                }
                low[row_i_off + i] = sum.sqrt();
            } else {
                low[row_i_off + j] = sum / low[row_j_off + j];
            }
        }
    }

    // Store `L^{-1}` transposed (`inv_low_t[col * n + row] = (L^{-1})_{row, col}`) so both
    // triangular inversion and `L^{-T} L^{-1}` read contiguous row-major slices with identical
    // IEEE-754 summation order.
    let mut inv_low_t = vec![0.0; n * n];
    for col in 0..n {
        let col_off = col * n;
        inv_low_t[col_off + col] = 1.0 / low[col_off + col];
        for row in (col + 1)..n {
            let low_row = &low[row * n + col..row * n + row];
            let inv_col = &inv_low_t[col_off + col..col_off + row];
            let mut sum = 0.0;
            for k in 0..low_row.len() {
                sum += low_row[k] * inv_col[k];
            }
            inv_low_t[col_off + row] = -sum / low[row * n + row];
        }
    }

    let mut out = vec![0.0; n * n];
    for i in 0..n {
        let row_i = &inv_low_t[i * n..(i + 1) * n];
        for j in i..n {
            let row_j = &inv_low_t[j * n..(j + 1) * n];
            let mut sum = 0.0;
            for k in j..n {
                sum += row_i[k] * row_j[k];
            }
            out[i * n + j] = sum;
            out[j * n + i] = sum;
        }
    }
    Some(out)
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
pub fn cody_erfc(x: f64) -> f64 {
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
