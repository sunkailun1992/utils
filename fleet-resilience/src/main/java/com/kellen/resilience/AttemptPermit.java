package com.kellen.resilience;

/**
 * 熔断放行的一次尝试：结束时按设计稿“什么算失败”登记一次结果，只认第一次登记。
 *
 * <p>三种结果：对方答了（含业务错误）是成功；没按时答、断开、过载是失败；没发出去、本地拒绝、调用方取消是不计。
 * 试探状态下“不计”会把唯一的试探名额还回去，下一个请求接着试探。调用方自己会重试的，可以凭 {@link #probing()} 把没发出去的
 * 试探留给同一调用的下一次尝试，调用结束时再登记，免得试探期间别的调用轮流拿走名额、各自重试。</p>
 */
public interface AttemptPermit {

    /** 什么也不记的空许可：{@code off} 档用它。 */
    AttemptPermit NONE = new AttemptPermit() {
        @Override
        public void succeeded() {
        }

        @Override
        public void failed(String category) {
        }

        @Override
        public void ignored() {
        }
    };

    /**
     * 对方答了：正常返回，或者业务错误、鉴权拒绝、500 等。
     */
    void succeeded();

    /**
     * 没等到回答，或者对方说自己不行。
     *
     * @param category 失败类别，只用 {@code timeout}、{@code disconnected}、{@code connect}、{@code overloaded}、{@code unsent}
     *                 五个词，打开熔断时写进日志
     */
    void failed(String category);

    /**
     * 不计：请求没发出去、本地拒绝、调用方取消。
     */
    void ignored();

    /**
     * 这个许可是不是这一轮试探唯一的名额、还没登记结果。这一轮已被别的结果结束（打开、关闭或换了配置）后为假，再拿它尝试就绕过了熔断，
     * 应当还掉（{@link #ignored()}）重新过熔断。
     *
     * @return 正在试探时为真；普通调用、空许可、已登记的为假
     */
    default boolean probing() {
        return false;
    }
}
